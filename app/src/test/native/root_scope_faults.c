/* Host-only cgroup fault model. Never opens the real cgroup filesystem. */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/types.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/wait.h>
#include <unistd.h>
static char fake_root[]="/tmp/daiyu-root-scope-test-XXXXXX";
static char fake_parent[128];
static int deny_flat,wrong_fs,deny_kill,deny_members,deny_handle;
static const char *missing_control;
static int fail_open,fail_stat,fail_unlink,interrupt_unlink,interrupt_stat;
static int preflight,pre_case,pre_ioctl_seen;
static int proc_test,dev_test,mount_calls,mount_failure;
static int fake_posix_openpt(int flags) {
    if(preflight && pre_case==3) { errno=EMFILE; return -1; }
    return posix_openpt(flags);
}
static int fake_ioctl(int fd,unsigned long request,void *arg) {
    if(preflight && pre_case==4 && request==TIOCSWINSZ) {
        pre_ioctl_seen=1; errno=EIO; return -1;
    }
    return ioctl(fd,request,arg);
}
static int fake_open(const char *path,int flags,...) {
    if(proc_test) return open(path,flags);
    assert(!preflight);
    assert(!strcmp(path,"/"));
    return open(fake_root,flags);
}
static int fake_openat(int parent,const char *path,int flags,...) {
    if(deny_kill && !strcmp(path,"cgroup.kill")) { errno=deny_kill; return -1; }
    if(deny_members && !strcmp(path,"cgroup.procs") && (flags&O_ACCMODE)==O_RDONLY) {
        errno=EACCES; return -1;
    }
    if(missing_control && !strcmp(path,missing_control)) { errno=ENOENT; return -1; }
    if(deny_flat && !strcmp(path,"uid_0")) { deny_flat=0; errno=EACCES; return -1; }
    if(fail_open && !strncmp(path,"daiyu-",6)) { fail_open=0; errno=EMFILE; return -1; }
    mode_t mode=0;
    if((flags&O_CREAT) || (flags&O_TMPFILE)==O_TMPFILE) {
        va_list arguments;
        va_start(arguments,flags);
        mode=va_arg(arguments,mode_t);
        va_end(arguments);
    }
    return openat(parent,path,flags,mode);
}
static int fake_fstat(int fd,struct stat *value) {
    if(fail_stat) { fail_stat=0; errno=EIO; return -1; }
    return fstat(fd,value);
}
static int fake_fstatat(int parent,const char *path,struct stat *value,int flags) {
    if(interrupt_stat) { interrupt_stat=0; errno=EINTR; return -1; }
    return fstatat(parent,path,value,flags);
}
static int fake_fstatfs(int fd,struct statfs *value) {
    int result=fstatfs(fd,value);
    if(!result) value->f_type=wrong_fs ? 0 : 0x63677270;
    return result;
}
static int fake_mkdirat(int parent,const char *path,mode_t mode) {
    int result=mkdirat(parent,path,mode);
    if(result<0 || proc_test) return result;
    int directory=openat(parent,path,O_RDONLY|O_DIRECTORY);
    assert(directory>=0);
    const char *names[]={"cgroup.type","cgroup.procs","cgroup.kill","cgroup.events"};
    const char *values[]={"domain\n","","","populated 0\n"};
    for(int i=0;i<4;i++) {
        int fd=openat(directory,names[i],O_CREAT|O_WRONLY,0600);
        assert(fd>=0 && write(fd,values[i],strlen(values[i]))==(ssize_t)strlen(values[i]));
        close(fd);
    }
    close(directory); return 0;
}
static int fake_unlinkat(int parent,const char *path,int flags) {
    if(interrupt_unlink) { interrupt_unlink=0; errno=EINTR; return -1; }
    if(fail_unlink) { fail_unlink=0; errno=EBUSY; return -1; }
    int directory=openat(parent,path,O_RDONLY|O_DIRECTORY);
    if(directory<0) return -1;
    const char *names[]={"cgroup.type","cgroup.procs","cgroup.kill","cgroup.events"};
    for(int i=0;i<4;i++) assert(unlinkat(directory,names[i],0)==0);
    close(directory); return unlinkat(parent,path,flags);
}
static int fake_mount(const char *source,const char *target,const char *type,unsigned long flags,const void *data) {
    assert(proc_test && data==NULL);
    if(type) { assert(!strcmp(source,"proc") && !strcmp(type,"proc")); assert(flags==(MS_NOSUID|MS_NODEV|MS_NOEXEC)); }
    else {
        assert(flags==(dev_test ? MS_BIND|MS_REC : MS_BIND));
        int sourcefd=-1; struct stat source_value;
        assert(sscanf(source,"/proc/self/fd/%d",&sourcefd)==1 && sourcefd>=0);
        assert(fstat(sourcefd,&source_value)==0 && S_ISDIR(source_value.st_mode));
    }
    int fd=-1; assert(sscanf(target,"/proc/self/fd/%d",&fd)==1 && fd>=0);
    struct stat value; assert(fstat(fd,&value)==0 && S_ISDIR(value.st_mode));
    mount_calls++;
    if(mount_failure) { errno=EPERM; return -1; }
    return 0;
}
static uid_t fake_uid(void) { return preflight && pre_case==0 ? 1000 : 0; }
#define posix_openpt fake_posix_openpt
#define ioctl(fd,request,arg) fake_ioctl(fd,request,(void *)(arg))
#define mount fake_mount
#include <sys/syscall.h>
static long test_pidfd_open(pid_t pid) {
    if(deny_handle) { errno=ENOSYS; return -1; }
    return syscall(__NR_pidfd_open,pid,0u);
}
#define DAIYU_TEST_PIDFD_OPEN test_pidfd_open
#define main pty_main_not_run
#define open fake_open
#define openat fake_openat
#define fstat fake_fstat
#define fstatat fake_fstatat
#define fstatfs fake_fstatfs
#define mkdirat fake_mkdirat
#define unlinkat fake_unlinkat
#define getuid fake_uid
#define geteuid fake_uid
#include "../../main/kotlin/app/daiyu/android/terminal/native/daiyu_pty.c"
#undef main
#undef DAIYU_TEST_PIDFD_OPEN
#undef mount
#undef posix_openpt
#undef ioctl
#undef open
#undef openat
#undef fstat
#undef fstatat
#undef fstatfs
#undef mkdirat
#undef unlinkat
#undef getuid
#undef geteuid
static int exists(void) {
    char path[256]; snprintf(path,sizeof(path),"%s/%s",fake_parent,root_scope.name);
    struct stat value; return stat(path,&value)==0;
}
static void verify_refusal(const unsigned char *bytes,size_t size,const char *step,int error) {
    const char *receipt="DROOT0 guest=0 scope_clean=1";
    if(step) {
        size_t n=strlen(step);
        assert(size>=9+n && bytes[0]=='B' && be32(bytes+1)==4+n);
        assert(be32(bytes+5)==(uint32_t)error && memcmp(bytes+9,step,n)==0);
        bytes+=9+n; size-=9+n;
    }
    assert(size==5+strlen(receipt) && bytes[0]=='F' && be32(bytes+1)==strlen(receipt));
    assert(memcmp(bytes+5,receipt,strlen(receipt))==0);
}
static void clean_failure_receipt(int fd,const char *step) {
    int error=errno;
    unsigned char bytes[128];
    ssize_t size=read(fd,bytes,sizeof(bytes));
    assert(size>0);
    verify_refusal(bytes,(size_t)size,step,error);
}
static void pre_scope_failures(void) {
    for(int which=0;which<8;which++) {
        int output[2]; assert(pipe(output)==0);
        pid_t child=fork(); assert(child>=0);
        if(child==0) {
            close(output[0]); assert(dup2(output[1],STDOUT_FILENO)>=0); close(output[1]);
            preflight=1; pre_case=which;
            char *args[]={"pty","--root-scope","24","80","--","/system/bin/chroot","/fixture","/bin/sh",NULL};
            int result;
            if(which>=6) {
                root_mode=1;
                if(which==6) close(STDOUT_FILENO);
                else {
                    int broken[2]; assert(pipe(broken)==0); close(broken[0]);
                    assert(dup2(broken[1],STDOUT_FILENO)>=0); close(broken[1]);
                    assert(signal(SIGPIPE,SIG_DFL)!=SIG_ERR);
                }
                result=root_pre_scope_failure(70);
                struct sigaction observed; assert(sigaction(SIGPIPE,NULL,&observed)==0 && observed.sa_handler==SIG_IGN);
                assert(out_len>0);
            } else if(which==5) {
                char *plain[]={"pty","invalid",NULL}; result=pty_main_not_run(2,plain);
            } else {
                if(which==2) args[2]="0";
                result=pty_main_not_run(which==1 ? 2 : 8,args);
                if(which==4) assert(pre_ioctl_seen);
            }
            _exit(result);
        }
        close(output[1]);
        unsigned char bytes[128]; size_t size=0; ssize_t n;
        while((n=read(output[0],bytes+size,sizeof(bytes)-size))>0) { size+=(size_t)n; assert(size<sizeof(bytes)); }
        assert(n==0); close(output[0]);
        int status; assert(waitpid(child,&status,0)==child && WIFEXITED(status));
        int expected=which==0 ? 77 : (which==1 || which==2 || which==5) ? 64 : 70;
        assert(WEXITSTATUS(status)==expected);
        if(which>=5) assert(size==0);
        else if(which==3) verify_refusal(bytes,size,"PTY_OPEN",EMFILE);
        else if(which==4) verify_refusal(bytes,size,"PTY_SIZE",EIO);
        else verify_refusal(bytes,size,NULL,0);
    }
}
static void proc_mount_faults(void) {
    char root[]="/tmp/daiyu-proc-test-XXXXXX"; assert(mkdtemp(root));
    char proc[256]; snprintf(proc,sizeof(proc),"%s/proc",root);
    proc_test=1; mount_calls=0;
    int rootfd=root_open_directory(root); assert(rootfd>=0);
    assert(root_mount_proc(rootfd)==0 && mount_calls==1);
    assert(root_mount_proc(rootfd)==0 && mount_calls==2);
    mount_failure=1; assert(root_mount_proc(rootfd)<0 && errno==EPERM && mount_calls==3);
    mount_failure=0; assert(rmdir(proc)==0);
    assert(symlink("/tmp",proc)==0);
    assert(root_mount_proc(rootfd)<0 && mount_calls==3); assert(unlink(proc)==0);
    int fd=open(proc,O_CREAT|O_WRONLY,0600); assert(fd>=0); close(fd);
    assert(root_mount_proc(rootfd)<0 && mount_calls==3); assert(unlink(proc)==0);
    close(rootfd); assert(rmdir(root)==0); proc_test=0;
}
static int dev_mount_faults(void) {
    int tests=0;
    char root[]="/tmp/daiyu-dev-test-XXXXXX"; assert(mkdtemp(root));
    char dev[256]; snprintf(dev,sizeof(dev),"%s/dev",root);
    proc_test=1; dev_test=1; mount_calls=0;
    int rootfd=root_open_directory(root); assert(rootfd>=0);
#define DEV_CHECK(expression) do { assert(expression); tests++; } while(0)
    DEV_CHECK(root_mount_dev(rootfd)==0 && mount_calls==1);
    DEV_CHECK(root_mount_dev(rootfd)==0 && mount_calls==2);
    mount_failure=1;
    DEV_CHECK(root_mount_dev(rootfd)<0 && errno==EPERM && mount_calls==3);
    mount_failure=0; assert(rmdir(dev)==0);
    assert(symlink("/tmp",dev)==0);
    DEV_CHECK(root_mount_dev(rootfd)<0 && mount_calls==3); assert(unlink(dev)==0);
    int fd=open(dev,O_CREAT|O_WRONLY,0600); assert(fd>=0); close(fd);
    DEV_CHECK(root_mount_dev(rootfd)<0 && mount_calls==3); assert(unlink(dev)==0);
#undef DEV_CHECK
    close(rootfd); assert(rmdir(root)==0); proc_test=0; dev_test=0;
    return tests;
}
static int workspace_mount_faults(void) {
    int tests=0;
    char root[]="/tmp/daiyu-workspace-test-XXXXXX"; assert(mkdtemp(root));
    char source[256],target[256],link[256],nested[256],file[256],dots[256];
    snprintf(source,sizeof(source),"%s/source",root); assert(mkdir(source,0700)==0);
    snprintf(target,sizeof(target),"%s/workspace",root);
    snprintf(link,sizeof(link),"%s/link",root);
    snprintf(nested,sizeof(nested),"%s/link/nested",root);
    snprintf(file,sizeof(file),"%s/file",root);
    snprintf(dots,sizeof(dots),"%s/./source",root);
    struct stat identity; assert(stat(source,&identity)==0);
    proc_test=1; mount_calls=0;
    int rootfd=root_open_directory(root); assert(rootfd>=0);
#define WORKSPACE_CHECK(expression) do { assert(expression); tests++; } while(0)
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino)==0 && mount_calls==1);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino)==0 && mount_calls==2);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino+1)<0 && errno==ESTALE && mount_calls==2);
    mount_failure=1;
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino)<0 && errno==EPERM && mount_calls==3);
    mount_failure=0; assert(rmdir(target)==0); assert(symlink(source,target)==0);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino)<0 && mount_calls==3);
    assert(unlink(target)==0); int fd=open(target,O_CREAT|O_WRONLY,0600); assert(fd>=0); close(fd);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,source,identity.st_dev,identity.st_ino)<0 && mount_calls==3);
    assert(unlink(target)==0); assert(symlink(source,link)==0);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,link,identity.st_dev,identity.st_ino)<0 && mount_calls==3);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,nested,identity.st_dev,identity.st_ino)<0 && mount_calls==3);
    fd=open(file,O_CREAT|O_WRONLY,0600); assert(fd>=0); close(fd);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,file,identity.st_dev,identity.st_ino)<0 && mount_calls==3);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,"relative",identity.st_dev,identity.st_ino)<0 && errno==EINVAL && mount_calls==3);
    WORKSPACE_CHECK(root_mount_workspace(rootfd,dots,identity.st_dev,identity.st_ino)<0 && errno==EINVAL && mount_calls==3);
    uint64_t number=0;
    WORKSPACE_CHECK(root_identity_number("18446744073709551615",&number)==0 && number==UINT64_MAX);
    WORKSPACE_CHECK(root_identity_number("18446744073709551616",&number)<0 && errno==ERANGE);
    WORKSPACE_CHECK(root_identity_number("-1",&number)<0 && errno==EINVAL);
    WORKSPACE_CHECK(root_identity_number("1x",&number)<0 && errno==EINVAL);
    WORKSPACE_CHECK(root_identity_number("",&number)<0 && errno==EINVAL);
#undef WORKSPACE_CHECK
    close(rootfd);
    assert(unlink(link)==0 && unlink(file)==0 && rmdir(source)==0 && rmdir(root)==0);
    proc_test=0; return tests;
}
static void layout_success(int output,const char *expected) {
    assert(root_create()==0);
    struct stat actual,wanted;
    assert(fstat(root_scope.parent,&actual)==0 && stat(expected,&wanted)==0);
    assert(actual.st_dev==wanted.st_dev && actual.st_ino==wanted.st_ino);
    assert(root_finish(-1,-1,0)==0);
    unsigned char receipt[256]; ssize_t size=read(output,receipt,sizeof(receipt));
    assert(size>5 && receipt[0]=='D' && 5+be32(receipt+1)==(size_t)size);
}
static int layout_faults(int output,int base) {
    int tests=0;
    char split[128]; snprintf(split,sizeof(split),"%s/sys/fs/cgroup/system/uid_0",fake_root);
    assert(root_create()<0 && errno==ENOENT); clean_failure_receipt(output,"CGROUP_PARENT"); tests++;
    assert(mkdirat(base,"system",0700)==0 && mkdir(split,0700)==0);
    layout_success(output,split); tests++;
    wrong_fs=1;
    assert(root_create()<0 && errno==ENODEV); clean_failure_receipt(output,"CGROUP_FS"); tests++;
    wrong_fs=0;
    assert(renameat(base,"system",base,"other")==0 && symlinkat("other",base,"system")==0);
    assert(root_create()<0); clean_failure_receipt(output,"CGROUP_PARENT"); tests++;
    assert(unlinkat(base,"system",0)==0 && renameat(base,"other",base,"system")==0);
    assert(symlink("system/uid_0",fake_parent)==0);
    assert(root_create()<0); clean_failure_receipt(output,"CGROUP_PARENT"); tests++;
    assert(unlink(fake_parent)==0 && mkdir(fake_parent,0700)==0);
    layout_success(output,fake_parent); tests++;
    deny_flat=1;
    assert(root_create()<0 && errno==EACCES); clean_failure_receipt(output,"CGROUP_PARENT"); tests++;
    assert(rmdir(split)==0 && unlinkat(base,"system",AT_REMOVEDIR)==0);
    layout_success(output,fake_parent); tests++;
    return tests;
}
static void mock_control(const char *name,const char *text) {
    int fd=openat(root_scope.dir,name,O_WRONLY|O_TRUNC|O_NOFOLLOW);
    assert(fd>=0 && write(fd,text,strlen(text))==(ssize_t)strlen(text));
    close(fd);
}
static void verify_adopted_drain(int output) {
    char want[160]; unsigned char got[192];
    int n=snprintf(want,sizeof(want),"DROOT2 scope=%s children=1 populated=0 reaped=1 removed=1",root_scope.name);
    ssize_t size=read(output,got,sizeof(got));
    assert(size==5+n && got[0]=='D' && be32(got+1)==(unsigned)n && !memcmp(got+5,want,(size_t)n));
}
static int adopted_faults(int output) {
    int tests=0;
    deny_kill=EIO;
    assert(root_create()<0 && errno==EIO); clean_failure_receipt(output,"CGROUP_KILL"); assert(!exists()); tests++;
    deny_kill=0; missing_control="cgroup.kill"; deny_members=1;
    assert(root_create()<0 && errno==EACCES); clean_failure_receipt(output,"CGROUP_MEMBERS"); assert(!exists()); tests++;
    deny_members=0; deny_handle=1;
    assert(root_create()<0 && errno==ENOSYS); clean_failure_receipt(output,"PID_HANDLE"); assert(!exists()); tests++;
    deny_handle=0;
    assert(root_create()==0 && root_scope.killfd<0 && root_scope.members>=0);
    assert(root_finish(-1,-1,0)==0 && !exists() && root_scope.members<0);
    verify_adopted_drain(output); tests++;
    assert(root_create()==0);
    const char *bad[]={"0\n","1\n","-1\n","2147483648\n","123","\n","abc\n"};
    for(size_t i=0;i<sizeof(bad)/sizeof(bad[0]);i++) {
        mock_control("cgroup.procs",bad[i]);
        assert(root_stop_members(millis()+500)<0 && errno==EPROTO); tests++;
    }
    assert(root_stop_members(millis()-1)<0 && errno==ETIMEDOUT); tests++;
    mock_control("cgroup.procs","");
    /* Real child and grandchild of this test only. First scan must not signal
     * the grandchild while its parent still owns it. The second follows adoption. */
    int report[2],gate[2],alive[2]; assert(pipe(report)==0 && pipe(gate)==0 && pipe(alive)==0);
    pid_t leader=fork(); assert(leader>=0);
    if(!leader) {
        alarm(3); close(report[0]); close(gate[1]); close(alive[0]);
        pid_t grand=fork(); assert(grand>=0);
        if(!grand) {
            alarm(3); close(report[1]); char byte;
            if(read(gate[0],&byte,1)!=1 || write(alive[1],&byte,1)!=1) _exit(2);
            for(;;) pause();
        }
        close(gate[0]); close(alive[1]);
        assert(write(report[1],&grand,sizeof(grand))==(ssize_t)sizeof(grand));
        for(;;) pause();
    }
    close(report[1]); close(gate[0]); close(alive[1]);
    pid_t grand; assert(read(report[0],&grand,sizeof(grand))==(ssize_t)sizeof(grand)); close(report[0]);
    char list[64],ack; snprintf(list,sizeof(list),"%d\n",(int)grand); mock_control("cgroup.procs",list);
    assert(root_stop_members(millis()+500)==0);
    assert(write(gate[1],"a",1)==1 && read(alive[0],&ack,1)==1 && ack=='a');
    close(gate[1]); close(alive[0]); tests++;
    int status;
    assert(kill(leader,SIGKILL)==0 && waitpid(leader,&status,0)==leader);
    assert(root_stop_members(millis()+500)==0 && waitpid(grand,&status,0)==grand);
    assert(WIFSIGNALED(status) && WTERMSIG(status)==SIGKILL); tests++;
    mock_control("cgroup.procs","");
    assert(root_finish(-1,-1,0)==0 && !exists()); verify_adopted_drain(output); tests++;
    assert(root_create()==0); mock_control("cgroup.events","populated 1\n"); mock_control("cgroup.procs","bad\n");
    assert(root_finish(-1,-1,0)==75 && exists());
    unsigned char failure[128]; assert(read(output,failure,sizeof(failure))==9 && failure[0]=='E' && be32(failure+5)==EPROTO);
    int parent=open(fake_parent,O_RDONLY|O_DIRECTORY);
    assert(parent>=0 && fake_unlinkat(parent,root_scope.name,AT_REMOVEDIR)==0); close(parent); tests++;
    missing_control=NULL;
    return tests;
}
int main(void) {
    int workspace_tests=workspace_mount_faults();
    int dev_tests=dev_mount_faults();
    proc_mount_faults();
    pre_scope_failures();
    assert(mkdtemp(fake_root));
    int tree=open(fake_root,O_RDONLY|O_DIRECTORY); assert(tree>=0);
    assert(mkdirat(tree,"sys",0700)==0 && mkdirat(tree,"sys/fs",0700)==0);
    assert(mkdirat(tree,"sys/fs/cgroup",0700)==0);
    int base=openat(tree,"sys/fs/cgroup",O_RDONLY|O_DIRECTORY); assert(base>=0);
    snprintf(fake_parent,sizeof(fake_parent),"%s/sys/fs/cgroup/uid_0",fake_root);
    int output[2]; assert(pipe(output)==0);
    int saved_stdout=dup(STDOUT_FILENO); assert(saved_stdout>=0);
    assert(dup2(output[1],STDOUT_FILENO)>=0); close(output[1]);
    root_mode=1;
    int layout_tests=layout_faults(output[0],base);
    int adopted_tests=adopted_faults(output[0]);
    close(base);
    const char *controls[]={"cgroup.type","cgroup.procs","cgroup.kill","cgroup.events"};
    const char *steps[]={"CGROUP_TYPE","CGROUP_PROCS","CGROUP_KILL","CGROUP_EVENTS"};
    for(int i=0;i<4;i++) {
        deny_kill=i==2 ? EACCES : 0;
        missing_control=controls[i];
        assert(root_create()<0 && errno==(i==2 ? EACCES : ENOENT));
        clean_failure_receipt(output[0],steps[i]);
        assert(!exists());
    }
    missing_control=NULL;
    fail_open=1; assert(root_create()<0 && errno==EMFILE); clean_failure_receipt(output[0],"CGROUP_OPEN"); assert(!exists());
    fail_stat=1; assert(root_create()<0 && errno==EIO); clean_failure_receipt(output[0],"CGROUP_OPEN"); assert(!exists());
    fail_open=1; interrupt_unlink=1;
    assert(root_create()<0 && errno==EMFILE); clean_failure_receipt(output[0],"CGROUP_OPEN"); assert(!exists());
    fail_open=1; fail_unlink=1;
    assert(root_create()<0 && errno==EBUSY && exists());
    unsigned char transcript[2048];
    ssize_t size=read(output[0],transcript,sizeof(transcript));
    assert(size>10 && transcript[0]=='S');
    size_t next=5+be32(transcript+1);
    assert(next+9==(size_t)size && transcript[next]=='E');
    int parent=open(fake_parent,O_RDONLY|O_DIRECTORY);
    assert(parent>=0 && fake_unlinkat(parent,root_scope.name,AT_REMOVEDIR)==0); close(parent);
    assert(root_create()==0);
    assert(frame('S',root_scope.name,strlen(root_scope.name))==0);
    assert(root_start_failed(-1,-1,70,EAGAIN)==70 && !exists());
    size=read(output[0],transcript,sizeof(transcript));
    assert(size>0 && transcript[0]=='S'); next=5+be32(transcript+1);
    assert(next+9<(size_t)size && transcript[next]=='E' && be32(transcript+next+5)==EAGAIN);
    next+=9; assert(transcript[next]=='D' && next+5+be32(transcript+next+1)==(size_t)size);
    for(int which=0;which<2;which++) {
        assert(root_create()==0);
        if(which==0) interrupt_stat=1; else interrupt_unlink=1;
        assert(root_finish(-1,-1,0)==0 && !exists());
        assert(!interrupt_stat && !interrupt_unlink);
        size=read(output[0],transcript,sizeof(transcript));
        assert(size>5 && transcript[0]=='D' && 5+be32(transcript+1)==(size_t)size);
    }
    assert(dup2(saved_stdout,STDOUT_FILENO)>=0); close(saved_stdout); close(output[0]);
    assert(rmdir(fake_parent)==0 && unlinkat(tree,"sys/fs/cgroup",AT_REMOVEDIR)==0);
    assert(unlinkat(tree,"sys/fs",AT_REMOVEDIR)==0 && unlinkat(tree,"sys",AT_REMOVEDIR)==0);
    close(tree); assert(rmdir(fake_root)==0);
    printf("root_scope_faults: %d passed\n",20+workspace_tests+dev_tests+layout_tests+4+adopted_tests); return 0;
}
