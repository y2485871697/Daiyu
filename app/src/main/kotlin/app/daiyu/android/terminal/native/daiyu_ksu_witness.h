/* A read-only companion to an already approved launch. No listener or command input.
 * The socket is bound by the app before su. Both ends check credentials. */
#include <stddef.h>
#include <sys/socket.h>
#include <sys/un.h>

static const char ksu_fixed_read[] =
    "set -eu\n"
    "umask 077\n"
    "export PATH=/system/bin LC_ALL=C TZ=UTC0\n"
    "fail() { printf 'E%s\\n' \"$1\"; exit \"$1\"; }\n"
    "cd / || exit 1\n"
    "[ \"$(/system/bin/id -u)\" = 0 ] || fail 1\n"
    "file=/data/adb/ksud\n"
    "fmt='%d:%i:%u:%g:%f:%s:%Y:%Z|%y|%z'\n"
    "while IFS= read -r -n 1 req; do\n"
    "    [ \"$req\" = V ] || exit 2\n"
    "    [ \"$(/system/bin/stat -c '%u:%g:%f' /data/adb)\" = 0:0:41c0 ] || fail 3\n"
    "    [ \"$(/system/bin/stat -c '%u:%g:%f' \"$file\")\" = 0:0:81ed ] || fail 4\n"
    "    first=$(/system/bin/stat -c \"$fmt\" \"$file\") || fail 5\n"
    "    bytes=$(/system/bin/stat -c %s \"$file\") || fail 6\n"
    "    [ \"$bytes\" -ge 1 ] && [ \"$bytes\" -le 33554432 ] || fail 7\n"
    "    {\n"
    "        [ \"$(/system/bin/stat -L -c \"$fmt\" /proc/self/fd/0)\" = \"$first\" ] || fail 8\n"
    "        sum=$(/system/bin/sha256sum) || fail 9\n"
    "        [ \"$(/system/bin/stat -L -c \"$fmt\" /proc/self/fd/0)\" = \"$first\" ] || fail 10\n"
    "    } < \"$file\"\n"
    "    [ \"$(/system/bin/stat -c \"$fmt\" \"$file\")\" = \"$first\" ] || fail 11\n"
    "    [ \"$(/system/bin/stat -c \"$fmt\" /system/bin/su)\" = \"$first\" ] || fail 12\n"
    "    printf '%s|%s\\n' \"$first\" \"${sum%% *}\"\n"
    "done"
    ;

static int ksu_witness(int argc,char **argv) {
    if(argc!=5 || getuid()!=0 || geteuid()!=0) return 77;
    const char *id=argv[2];
    if(strlen(id)!=32 || strspn(id,"0123456789abcdef")!=32) return 64;
    char *end;
    long uid=strtol(argv[3],&end,10);
    if(*end || !*argv[3] || uid>INT32_MAX || (uid!=0 && uid<10000)) return 64;
    long pid=strtol(argv[4],&end,10);
    if(*end || pid<=1 || pid>INT32_MAX) return 64;
    struct sockaddr_un addr={.sun_family=AF_UNIX};
    int n=snprintf(addr.sun_path+1,sizeof(addr.sun_path)-1,"dy-ksu-%s",id);
    if(n!=39) return 64;
    int fd=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);
    if(fd<3 || connect(fd,(struct sockaddr *)&addr,offsetof(struct sockaddr_un,sun_path)+1+n)<0) return 69;
    struct ucred peer;
    socklen_t size=sizeof(peer);
    if(getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&peer,&size)<0 || size!=sizeof(peer) ||
        peer.uid!=(uid_t)uid || peer.pid!=(pid_t)pid) return 77;
    if(dup2(fd,0)<0 || dup2(fd,1)<0) return 74;
    close(fd);
    char *const args[]={"/system/bin/sh","-c",(char *)ksu_fixed_read,NULL};
    char *const env[]={"PATH=/system/bin","HOME=/",NULL};
    execve(args[0],args,env);
    return 71;
}
