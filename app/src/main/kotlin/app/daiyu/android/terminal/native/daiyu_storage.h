/* Host only. Never invoke guest tools, follow links, change modes or cross a mount. */
#ifndef DAIYU_STORAGE_H
#define DAIYU_STORAGE_H
#include "daiyu_rootfs_backup.h"
#include <strings.h>

struct storage_total { uint64_t bytes, stamp; int recent; };
enum storage_area { ST_BASE, ST_VAR, ST_CACHE, ST_APT, ST_DEBS, ST_TMP, ST_OTHER, ST_WORK, ST_GIT };
static uint64_t storage_sizes[3], storage_candidates[2], storage_stamps[2], storage_cutoff;
static int storage_apply, storage_read_only, storage_workspace;
static uint64_t storage_work_bytes[3];
/* Metadata walks do not serialize backup entries. Bound work independently, and
 * keep the open-addressed hardlink table below half load even on large trees. */
#define STORAGE_ENTRIES 8388608u
static unsigned storage_entries, storage_erasures, storage_links;

static enum storage_area storage_next(enum storage_area area, const char *name) {
    if (area == ST_GIT) return ST_GIT;
    if (area == ST_WORK) return !strcmp(name, ".git") ? ST_GIT : ST_WORK;
    if (area == ST_BASE && !strcmp(name, "tmp")) return ST_TMP;
    if (area == ST_BASE && !strcmp(name, "var")) return ST_VAR;
    if (area == ST_VAR && !strcmp(name, "cache")) return ST_CACHE;
    if (area == ST_CACHE && !strcmp(name, "apt")) return ST_APT;
    if (area == ST_APT && !strcmp(name, "archives")) return ST_DEBS;
    return ST_OTHER;
}

/* Only expired mktemp-style Daiyu scratch trees or direct archive files. */
static int storage_kind(enum storage_area area, const char *name, const struct stat *st) {
    size_t n = strlen(name);
    if (area == ST_TMP && S_ISDIR(st->st_mode) && n > 13 && !strncmp(name, "daiyu-", 6) &&
        name[n-7] == '.' && strspn(name+n-6, "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz") == 6) return 0;
    if (area == ST_DEBS && S_ISREG(st->st_mode) && n > 4 && !strcmp(name+n-4, ".deb")) return 1;
    return -1;
}

/* Fingerprint the preview to reject changed candidates. The access boundary is the
 * exclusive generation lease, verified directory descriptors and fixed allowlist. */
static uint64_t storage_mix(uint64_t a, uint64_t b) { return (a ^ b) * UINT64_C(1099511628211); }
static struct storage_total storage_walk(int parent, const char *name, const struct stat *st,
        enum storage_area area, unsigned depth, int erase) {
    rb_need(depth <= 96 && (erase ? ++storage_erasures : ++storage_entries) <= STORAGE_ENTRIES, "storage limit");
    struct storage_total result = { (uint64_t)st->st_blocks * 512, st->st_ino,
        st->st_mtim.tv_sec >= (int64_t)storage_cutoff || st->st_ctim.tv_sec >= (int64_t)storage_cutoff };
    for (const unsigned char *p = (const unsigned char *)name; *p; ++p) result.stamp = storage_mix(result.stamp, *p);
    result.stamp = storage_mix(storage_mix(result.stamp, st->st_ctim.tv_sec), st->st_ctim.tv_nsec);
    result.stamp = storage_mix(result.stamp, st->st_size);
    if (!S_ISDIR(st->st_mode)) {
        if (st->st_nlink > 1) {
            struct rb_link *entry = rb_find_link(st->st_dev, st->st_ino);
            if (entry->path) result.bytes = 0;
            else {
                rb_need(++storage_links <= RB_LINKS / 2, "storage link limit");
                *entry = (struct rb_link){st->st_dev, st->st_ino, "seen"};
            }
            result.recent = 1;
        }
        if (!S_ISREG(st->st_mode) && !S_ISLNK(st->st_mode)) result.recent = 1;
    } else {
        int fd = openat(parent, name, O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        if (fd < 0 && errno == ENOENT && storage_read_only) return (struct storage_total){0,0,1};
        if (fd < 0) rb_fail("storage open");
        struct stat actual;
        rb_same_mount(fd);
        rb_need(!fstat(fd, &actual) && actual.st_dev == st->st_dev && actual.st_ino == st->st_ino, "storage directory changed");
        DIR *dir = fdopendir(fd);
        if (!dir) rb_fail("storage directory");
        for (;;) {
            errno = 0;
            struct dirent *entry = readdir(dir);
            if (!entry) { if (errno) rb_fail("storage list"); break; }
            const char *leaf = entry->d_name;
            if (!strcmp(leaf, ".") || !strcmp(leaf, "..")) continue;
            struct stat child;
            if (fstatat(fd, leaf, &child, AT_SYMLINK_NOFOLLOW)) {
                if (storage_read_only && errno == ENOENT) { result.recent = 1; continue; }
                rb_fail("storage stat");
            }
            rb_need(child.st_dev == st->st_dev, "storage volume changed");
            enum storage_area next = storage_next(area, leaf);
            int kind = storage_kind(area, leaf, &child);
            struct storage_total part = storage_walk(fd, leaf, &child, next, depth+1, erase);
            if (next == ST_TMP) storage_sizes[0] = part.bytes;
            if (next == ST_APT) storage_sizes[1] = part.bytes;
            if (kind >= 0 && !part.recent) {
                storage_candidates[kind] += part.bytes;
                storage_stamps[kind] += part.stamp;
                if (storage_apply & (1 << kind)) storage_walk(fd, leaf, &child, next, depth+1, 1);
            }
            result.bytes += part.bytes;
            result.recent |= part.recent;
            result.stamp += storage_mix(part.stamp, part.bytes);
        }
        closedir(dir);
    }
    if (storage_workspace) {
        size_t n = strlen(name);
        int apk = S_ISREG(st->st_mode) && n >= 4 && !strcasecmp(name+n-4, ".apk");
        int category = area == ST_GIT ? 0 : (apk ? 1 : 2);
        storage_work_bytes[category] += S_ISDIR(st->st_mode) ? (uint64_t)st->st_blocks * 512 : result.bytes;
    }
    if (erase) {
        struct stat now;
        rb_need(!result.recent && !fstatat(parent, name, &now, AT_SYMLINK_NOFOLLOW) &&
            now.st_dev == st->st_dev && now.st_ino == st->st_ino, "storage replacement");
        if (unlinkat(parent, name, S_ISDIR(st->st_mode) ? AT_REMOVEDIR : 0)) rb_fail("storage remove");
    }
    return result;
}

static void storage_scan(const struct stat *root) {
    memset(storage_stamps, 0, sizeof(storage_stamps));
    memset(storage_candidates, 0, sizeof(storage_candidates));
    storage_entries = storage_erasures = storage_links = 0;
    rb_links = calloc(RB_LINKS, sizeof(*rb_links));
    if (!rb_links) rb_fail("storage index");
    storage_sizes[2] = storage_walk(rb_rootfd, ".", root, storage_workspace ? ST_WORK : ST_BASE, 0, 0).bytes;
    free(rb_links);
}
static int storage_main(int argc, char **argv) {
    storage_workspace = argc >= 2 && !strcmp(argv[1], "--storage-workspace");
    if (!storage_workspace && (argc < 2 || strcmp(argv[1], "--storage-cache"))) return -1;
    rb_need(argc == (storage_workspace ? 5 : 11), "storage arguments");
    rb_rootfd = rb_open_root(argv[2]);
    struct stat root;
    rb_need(!fstat(rb_rootfd, &root) && (uint64_t)root.st_dev == rb_number(argv[3]) &&
        (uint64_t)root.st_ino == rb_number(argv[4]), "storage root changed");
    rb_mount = rb_mnt(rb_rootfd);
    if (storage_workspace) {
        storage_read_only = 1;
        storage_scan(&root);
        close(rb_rootfd);
        printf("DSW1 %llu %llu %llu\n", (unsigned long long)storage_work_bytes[0],
            (unsigned long long)storage_work_bytes[1], (unsigned long long)storage_work_bytes[2]);
        return 0;
    }
    storage_cutoff = rb_number(argv[5]);
    uint64_t mask = rb_number(argv[6]);
    storage_read_only = mask == 0;
    time_t now = time(NULL);
    rb_need(now > 86400 && storage_cutoff <= (uint64_t)(now - 86400) && mask <= 3, "storage arguments");
    storage_scan(&root);
    if (mask) {
        for (int i = 0; i < 2; ++i) if (mask & (1u << i)) {
            rb_need(storage_candidates[i] == rb_number(argv[7+i]) && storage_stamps[i] == rb_number(argv[9+i]), "storage preview changed");
        }
        storage_apply = (int)mask;
        storage_scan(&root);
    }
    close(rb_rootfd);
    printf("DST1 %llu %llu %llu %llu %llu %llu %llu\n",
        (unsigned long long)storage_sizes[0], (unsigned long long)storage_sizes[1], (unsigned long long)storage_sizes[2],
        (unsigned long long)storage_candidates[0], (unsigned long long)storage_candidates[1],
        (unsigned long long)storage_stamps[0], (unsigned long long)storage_stamps[1]);
    return 0;
}
#endif
