#pragma once

#include <stdint.h>
#include <stddef.h>

namespace lx {

// Fixed virtual address for the raw syscall trampoline page.
// Placed in a quiet high user-space region on 39-bit / 48-bit ARM64 & 48-bit x86_64 Linux.
// seccomp-bpf whitelists instruction_pointer in [kTrampolineBase, kTrampolineBase + kTrampolineSize).
constexpr uint64_t kTrampolineBase = 0x6e00000000ULL;
constexpr uint64_t kTrampolineSize = 0x1000ULL;
constexpr uint64_t kPageSize       = 4096ULL;
constexpr size_t   kPathMax        = 4096;

#if defined(__aarch64__)
// Linux ARM64 (asm-generic) syscall numbers
constexpr long NR_getxattr      = 8;
constexpr long NR_lgetxattr     = 9;
constexpr long NR_listxattr     = 11;
constexpr long NR_llistxattr    = 12;
constexpr long NR_getcwd        = 17;
constexpr long NR_dup           = 23;
constexpr long NR_dup3          = 24;
constexpr long NR_fcntl         = 25;
constexpr long NR_inotify_add_watch = 27;
constexpr long NR_ioctl         = 29;
constexpr long NR_flock         = 32;
constexpr long NR_mkdirat       = 34;
constexpr long NR_unlinkat      = 35;
constexpr long NR_symlinkat     = 36;
constexpr long NR_linkat        = 37;
constexpr long NR_renameat      = 38;
constexpr long NR_statfs        = 43;
constexpr long NR_truncate      = 45;
constexpr long NR_ftruncate     = 46;
constexpr long NR_faccessat     = 48;
constexpr long NR_chdir         = 49;
constexpr long NR_chroot        = 51;
constexpr long NR_fchmodat      = 53;
constexpr long NR_fchownat      = 54;
constexpr long NR_fchown        = 55;
constexpr long NR_openat        = 56;
constexpr long NR_close         = 57;
constexpr long NR_lseek         = 62;
constexpr long NR_read          = 63;
constexpr long NR_write         = 64;
constexpr long NR_pread64       = 67;
constexpr long NR_pwrite64      = 68;
constexpr long NR_readlinkat    = 78;
constexpr long NR_newfstatat    = 79;
constexpr long NR_fstat         = 80;
constexpr long NR_utimensat     = 88;
constexpr long NR_capget        = 90;
constexpr long NR_capset        = 91;
constexpr long NR_exit          = 93;
constexpr long NR_exit_group    = 94;
constexpr long NR_futex         = 98;
constexpr long NR_clock_gettime = 113;
constexpr long NR_sched_setaffinity = 122;
constexpr long NR_sched_getaffinity = 123;
constexpr long NR_rt_sigaction  = 134;
constexpr long NR_rt_sigprocmask = 135;
constexpr long NR_rt_sigpending = 136;
constexpr long NR_rt_sigreturn  = 139;
constexpr long NR_setregid      = 143;
constexpr long NR_setgid        = 144;
constexpr long NR_setreuid      = 145;
constexpr long NR_setuid        = 146;
constexpr long NR_setresuid     = 147;
constexpr long NR_getresuid     = 148;
constexpr long NR_setresgid     = 149;
constexpr long NR_getresgid     = 150;
constexpr long NR_setfsuid      = 151;
constexpr long NR_setfsgid      = 152;
constexpr long NR_getgroups     = 158;
constexpr long NR_setgroups     = 159;
constexpr long NR_uname         = 160;
constexpr long NR_umask         = 166;
constexpr long NR_prctl         = 167;
constexpr long NR_getpid        = 172;
constexpr long NR_getuid        = 174;
constexpr long NR_geteuid       = 175;
constexpr long NR_getgid        = 176;
constexpr long NR_getegid       = 177;
constexpr long NR_sysinfo       = 179;
constexpr long NR_shmget        = 194;
constexpr long NR_shmctl        = 195;
constexpr long NR_shmat         = 196;
constexpr long NR_shmdt         = 197;
constexpr long NR_socket        = 198;
constexpr long NR_bind          = 200;
constexpr long NR_accept        = 202;
constexpr long NR_connect       = 203;
constexpr long NR_getsockname   = 204;
constexpr long NR_getpeername   = 205;
constexpr long NR_getsockopt    = 209;
constexpr long NR_sendmsg       = 211;
constexpr long NR_recvmsg       = 212;
constexpr long NR_munmap        = 215;
constexpr long NR_execve        = 221;
constexpr long NR_mmap          = 222;
constexpr long NR_mprotect      = 226;
constexpr long NR_accept4       = 242;
constexpr long NR_fanotify_mark = 263;
constexpr long NR_renameat2     = 276;
constexpr long NR_seccomp       = 277;
constexpr long NR_getrandom     = 278;
constexpr long NR_memfd_create  = 279;
constexpr long NR_execveat      = 281;
constexpr long NR_statx         = 291;
constexpr long NR_clone3        = 435;
constexpr long NR_close_range   = 436;
constexpr long NR_openat2       = 437;
constexpr long NR_faccessat2    = 439;
constexpr long NR_fchmodat2     = 452;
#elif defined(__x86_64__)
// Linux x86_64 (asm/unistd_64.h) syscall numbers
constexpr long NR_read          = 0;
constexpr long NR_write         = 1;
constexpr long NR_open          = 2;
constexpr long NR_close         = 3;
constexpr long NR_stat          = 4;
constexpr long NR_fstat         = 5;
constexpr long NR_lstat         = 6;
constexpr long NR_poll          = 7;
constexpr long NR_lseek         = 8;
constexpr long NR_mmap          = 9;
constexpr long NR_mprotect      = 10;
constexpr long NR_munmap        = 11;
constexpr long NR_rt_sigaction  = 13;
constexpr long NR_rt_sigprocmask = 14;
constexpr long NR_rt_sigreturn  = 15;
constexpr long NR_ioctl         = 16;
constexpr long NR_pread64       = 17;
constexpr long NR_pwrite64      = 18;
constexpr long NR_access        = 21;
constexpr long NR_pipe          = 22;
constexpr long NR_select        = 23;
constexpr long NR_shmget        = 29;
constexpr long NR_shmat         = 30;
constexpr long NR_shmctl        = 31;
constexpr long NR_dup           = 32;
constexpr long NR_dup2          = 33;
constexpr long NR_pause         = 34;
constexpr long NR_alarm         = 37;
constexpr long NR_setitimer     = 38;
constexpr long NR_getpid        = 39;
constexpr long NR_socket        = 41;
constexpr long NR_connect       = 42;
constexpr long NR_accept        = 43;
constexpr long NR_sendmsg       = 46;
constexpr long NR_recvmsg       = 47;
constexpr long NR_bind          = 49;
constexpr long NR_getsockname   = 51;
constexpr long NR_getpeername   = 52;
constexpr long NR_getsockopt    = 55;
constexpr long NR_clone         = 56;
constexpr long NR_fork          = 57;
constexpr long NR_vfork         = 58;
constexpr long NR_execve        = 59;
constexpr long NR_exit          = 60;
constexpr long NR_uname         = 63;
constexpr long NR_shmdt         = 67;
constexpr long NR_fcntl         = 72;
constexpr long NR_flock         = 73;
constexpr long NR_truncate      = 76;
constexpr long NR_ftruncate     = 77;
constexpr long NR_getdents      = 78;
constexpr long NR_getcwd        = 79;
constexpr long NR_chdir         = 80;
constexpr long NR_rename        = 82;
constexpr long NR_mkdir         = 83;
constexpr long NR_rmdir         = 84;
constexpr long NR_creat         = 85;
constexpr long NR_link          = 86;
constexpr long NR_unlink        = 87;
constexpr long NR_symlink       = 88;
constexpr long NR_readlink      = 89;
constexpr long NR_chmod         = 90;
constexpr long NR_chown         = 92;
constexpr long NR_fchown        = 93;
constexpr long NR_clone3        = 435;
constexpr long NR_lchown        = 94;
constexpr long NR_umask         = 95;
constexpr long NR_gettimeofday  = 96;
constexpr long NR_sysinfo       = 99;
constexpr long NR_getuid        = 102;
constexpr long NR_getgid        = 104;
constexpr long NR_setuid        = 105;
constexpr long NR_setgid        = 106;
constexpr long NR_geteuid       = 107;
constexpr long NR_getegid       = 108;
constexpr long NR_getpgrp       = 111;
constexpr long NR_setreuid      = 113;
constexpr long NR_setregid      = 114;
constexpr long NR_getgroups     = 115;
constexpr long NR_setgroups     = 116;
constexpr long NR_setresuid     = 117;
constexpr long NR_getresuid     = 118;
constexpr long NR_setresgid     = 119;
constexpr long NR_getresgid     = 120;
constexpr long NR_getpgid       = 121;
constexpr long NR_setfsuid      = 122;
constexpr long NR_setfsgid      = 123;
constexpr long NR_capget        = 125;
constexpr long NR_capset        = 126;
constexpr long NR_rt_sigpending = 127;
constexpr long NR_utime         = 132;
constexpr long NR_statfs        = 137;
constexpr long NR_prctl         = 157;
constexpr long NR_arch_prctl    = 158;
constexpr long NR_chroot        = 161;
constexpr long NR_getxattr      = 191;
constexpr long NR_lgetxattr     = 192;
constexpr long NR_listxattr     = 194;
constexpr long NR_llistxattr    = 195;
constexpr long NR_time          = 201;
constexpr long NR_futex         = 202;
constexpr long NR_sched_setaffinity = 203;
constexpr long NR_sched_getaffinity = 204;
constexpr long NR_epoll_create  = 213;
constexpr long NR_getdents64    = 217;
constexpr long NR_clock_gettime = 228;
constexpr long NR_exit_group    = 231;
constexpr long NR_epoll_wait    = 232;
constexpr long NR_utimes        = 235;
constexpr long NR_inotify_init  = 253;
constexpr long NR_inotify_add_watch = 254;
constexpr long NR_openat        = 257;
constexpr long NR_mkdirat       = 258;
constexpr long NR_fchownat      = 260;
constexpr long NR_futimesat     = 261;
constexpr long NR_newfstatat    = 262;
constexpr long NR_unlinkat      = 263;
constexpr long NR_renameat      = 264;
constexpr long NR_linkat        = 265;
constexpr long NR_symlinkat     = 266;
constexpr long NR_readlinkat    = 267;
constexpr long NR_fchmodat      = 268;
constexpr long NR_faccessat     = 269;
constexpr long NR_pselect6      = 270;
constexpr long NR_ppoll         = 271;
constexpr long NR_utimensat     = 280;
constexpr long NR_epoll_pwait   = 281;
constexpr long NR_signalfd      = 282;
constexpr long NR_eventfd       = 284;
constexpr long NR_accept4       = 288;
constexpr long NR_signalfd4     = 289;
constexpr long NR_eventfd2      = 290;
constexpr long NR_epoll_create1 = 291;
constexpr long NR_dup3          = 292;
constexpr long NR_pipe2         = 293;
constexpr long NR_inotify_init1 = 294;
constexpr long NR_fanotify_mark = 301;
constexpr long NR_renameat2     = 316;
constexpr long NR_seccomp       = 317;
constexpr long NR_getrandom     = 318;
constexpr long NR_memfd_create  = 319;
constexpr long NR_execveat      = 322;
constexpr long NR_statx         = 332;
constexpr long NR_close_range   = 436;
constexpr long NR_openat2       = 437;
constexpr long NR_faccessat2    = 439;
constexpr long NR_fchmodat2     = 452;
#else
#error "Unsupported architecture"
#endif

// Errno values (negative returned by raw Linux syscalls)
constexpr long LX_EPERM         = 1;
constexpr long LX_ENOENT        = 2;
constexpr long LX_EINTR         = 4;
constexpr long LX_ENOEXEC       = 8;
constexpr long LX_EBADF         = 9;
constexpr long LX_EAGAIN        = 11;
constexpr long LX_ENOMEM        = 12;
constexpr long LX_EACCES        = 13;
constexpr long LX_EFAULT        = 14;
constexpr long LX_EBUSY         = 16;
constexpr long LX_EEXIST        = 17;
constexpr long LX_ENOTDIR       = 20;
constexpr long LX_EINVAL        = 22;
constexpr long LX_ENOTTY        = 25;
constexpr long LX_ERANGE        = 34;
constexpr long LX_ENOSYS        = 38;
constexpr long LX_ELOOP         = 40;
constexpr long LX_ENODATA       = 61;
constexpr long LX_ENAMETOOLONG  = 36;
constexpr long LX_E2BIG         = 7;

// openat / *at flags
constexpr int LX_AT_FDCWD            = -100;
constexpr int LX_AT_SYMLINK_NOFOLLOW = 0x100;
constexpr int LX_AT_REMOVEDIR        = 0x200;
constexpr int LX_AT_SYMLINK_FOLLOW   = 0x400;
constexpr int LX_AT_EMPTY_PATH       = 0x1000;

constexpr int LX_O_RDONLY    = 00;
constexpr int LX_O_WRONLY    = 01;
constexpr int LX_O_RDWR      = 02;
constexpr int LX_O_ACCMODE   = 03;
constexpr int LX_O_CREAT     = 0100;
constexpr int LX_O_EXCL      = 0200;
constexpr int LX_O_TRUNC     = 01000;
#if defined(__aarch64__)
constexpr int LX_O_DIRECTORY = 040000;
constexpr int LX_O_NOFOLLOW  = 0100000;
#elif defined(__x86_64__)
constexpr int LX_O_DIRECTORY = 0200000;
constexpr int LX_O_NOFOLLOW  = 0400000;
#endif
constexpr int LX_O_CLOEXEC   = 02000000;
constexpr int LX_O_PATH      = 010000000;

// mmap / mprotect flags
constexpr int LX_PROT_NONE  = 0x0;
constexpr int LX_PROT_READ  = 0x1;
constexpr int LX_PROT_WRITE = 0x2;
constexpr int LX_PROT_EXEC  = 0x4;

constexpr int LX_MAP_SHARED            = 0x01;
constexpr int LX_MAP_PRIVATE           = 0x02;
constexpr int LX_MAP_FIXED             = 0x10;
constexpr int LX_MAP_ANONYMOUS         = 0x20;
constexpr int LX_MAP_FIXED_NOREPLACE   = 0x100000;

// lseek whence
constexpr int LX_SEEK_SET = 0;
constexpr int LX_SEEK_END = 2;

// fcntl / memfd / clocks / futex / socket
constexpr int LX_O_NONBLOCK      = 04000;
constexpr int LX_F_DUPFD         = 0;
constexpr int LX_F_GETFL         = 3;
constexpr int LX_F_SETFL         = 4;
constexpr int LX_F_DUPFD_CLOEXEC = 1030;
constexpr unsigned int LX_MFD_CLOEXEC = 1U;
constexpr int LX_CLOCK_REALTIME  = 0;
constexpr int LX_CLOCK_MONOTONIC = 1;
constexpr int LX_CLOCK_BOOTTIME  = 7;
constexpr int LX_FUTEX_WAIT      = 0;
constexpr int LX_SOCK_STREAM     = 1;
constexpr int LX_SOCK_CLOEXEC    = 02000000;
constexpr int LX_SCM_RIGHTS      = 1;
constexpr int LX_MSG_NOSIGNAL    = 0x4000;
constexpr uint32_t LX_S_IFCHR    = 0020000U;

struct lx_sysinfo {
    long uptime;
    unsigned long loads[3];
    unsigned long totalram;
    unsigned long freeram;
    unsigned long sharedram;
    unsigned long bufferram;
    unsigned long totalswap;
    unsigned long freeswap;
    uint16_t procs;
    uint16_t pad;
    unsigned long totalhigh;
    unsigned long freehigh;
    uint32_t mem_unit;
    char _f[64];
};

// signals
constexpr int LX_SIGSYS          = 31;
constexpr int LX_SYS_SECCOMP     = 1;
constexpr unsigned long LX_SA_SIGINFO  = 0x00000004UL;
constexpr unsigned long LX_SA_RESTORER = 0x04000000UL;
constexpr unsigned long LX_SA_NODEFER  = 0x40000000UL;
constexpr int LX_SIG_SETMASK     = 2;

// prctl / seccomp
constexpr int LX_PR_SET_NO_NEW_PRIVS   = 38;
constexpr int LX_SECCOMP_SET_MODE_FILTER = 1;
constexpr uint32_t LX_AUDIT_ARCH_AARCH64 = 0xC00000B7U;
constexpr uint32_t LX_AUDIT_ARCH_X86_64  = 0xC000003EU;
#if defined(__aarch64__)
constexpr uint32_t LX_AUDIT_ARCH_NATIVE  = LX_AUDIT_ARCH_AARCH64;
#elif defined(__x86_64__)
constexpr uint32_t LX_AUDIT_ARCH_NATIVE  = LX_AUDIT_ARCH_X86_64;
#endif
constexpr uint32_t LX_SECCOMP_RET_TRAP   = 0x00030000U;
constexpr uint32_t LX_SECCOMP_RET_ALLOW  = 0x7FFF0000U;

// socket & inotify & statx & SysV IPC constants
constexpr uint16_t LX_AF_UNIX     = 1;
constexpr int      LX_SOL_SOCKET  = 1;
constexpr int      LX_SCM_CREDENTIALS = 2;
constexpr int      LX_SO_PEERCRED = 17;
constexpr uint32_t LX_IN_DONT_FOLLOW = 0x02000000U;
constexpr int      LX_F_OK        = 0;
constexpr uint32_t LX_STATX_BASIC_STATS = 0x000007ffU;

constexpr int      LX_IPC_PRIVATE = 0;
constexpr int      LX_IPC_CREAT   = 01000;
constexpr int      LX_IPC_EXCL    = 02000;
constexpr int      LX_IPC_RMID    = 0;
constexpr int      LX_IPC_SET     = 1;
constexpr int      LX_IPC_STAT    = 2;
constexpr int      LX_IPC_64      = 0x0100;

constexpr int      LX_SHM_RDONLY  = 010000;
constexpr int      LX_SHM_RND     = 020000;
constexpr int      LX_SHM_REMAP   = 040000;
constexpr int      LX_SHM_EXEC    = 0100000;

struct lx_ucred {
    uint32_t pid;
    uint32_t uid;
    uint32_t gid;
};

struct lx_utsname {
    char sysname[65];
    char nodename[65];
    char release[65];
    char version[65];
    char machine[65];
    char domainname[65];
};
static_assert(sizeof(lx_utsname) == 390, "lx_utsname size mismatch");

struct lx_msghdr {
    void*    msg_name;
    int32_t  msg_namelen;
    int32_t  _pad0;
    void*    msg_iov;
    size_t   msg_iovlen;
    void*    msg_control;
    size_t   msg_controllen;
    int32_t  msg_flags;
    int32_t  _pad1;
};

struct lx_cmsghdr {
    size_t   cmsg_len;
    int32_t  cmsg_level;
    int32_t  cmsg_type;
};

static_assert(sizeof(lx_msghdr) == 56, "lx_msghdr size mismatch");
static_assert(sizeof(lx_cmsghdr) == 16, "lx_cmsghdr size mismatch");

#if defined(__aarch64__)
struct lx_stat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint32_t st_mode;
    uint32_t st_nlink;
    uint32_t st_uid;
    uint32_t st_gid;
    uint64_t st_rdev;
    uint64_t __pad1;
    int64_t  st_size;
    int32_t  st_blksize;
    int32_t  __pad2;
    int64_t  st_blocks;
    int64_t  st_atime;
    uint64_t st_atime_nsec;
    int64_t  st_mtime;
    uint64_t st_mtime_nsec;
    int64_t  st_ctime;
    uint64_t st_ctime_nsec;
    uint32_t __unused4;
    uint32_t __unused5;
};
static_assert(sizeof(lx_stat) == 128, "lx_stat size mismatch");
#elif defined(__x86_64__)
struct lx_stat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint64_t st_nlink;
    uint32_t st_mode;
    uint32_t st_uid;
    uint32_t st_gid;
    uint32_t __pad0;
    uint64_t st_rdev;
    int64_t  st_size;
    int64_t  st_blksize;
    int64_t  st_blocks;
    int64_t  st_atime;
    uint64_t st_atime_nsec;
    int64_t  st_mtime;
    uint64_t st_mtime_nsec;
    int64_t  st_ctime;
    uint64_t st_ctime_nsec;
    int64_t  __linux_unused[3];
};
static_assert(sizeof(lx_stat) == 144, "lx_stat size mismatch");
#endif

struct lx_utimbuf {
    long actime;
    long modtime;
};

struct lx_timeval {
    long tv_sec;
    long tv_usec;
};

struct lx_timespec {
    long tv_sec;
    long tv_nsec;
};

struct lx_itimerval {
    lx_timeval it_interval;
    lx_timeval it_value;
};

struct lx_statx_timestamp {
    int64_t  tv_sec;
    uint32_t tv_nsec;
    int32_t  __reserved;
};

struct lx_statx {
    uint32_t stx_mask;
    uint32_t stx_blksize;
    uint64_t stx_attributes;
    uint32_t stx_nlink;
    uint32_t stx_uid;
    uint32_t stx_gid;
    uint16_t stx_mode;
    uint16_t __spare0[1];
    uint64_t stx_ino;
    uint64_t stx_size;
    uint64_t stx_blocks;
    uint64_t stx_attributes_mask;
    lx_statx_timestamp stx_atime;
    lx_statx_timestamp stx_btime;
    lx_statx_timestamp stx_ctime;
    lx_statx_timestamp stx_mtime;
    uint32_t stx_rdev_major;
    uint32_t stx_rdev_minor;
    uint32_t stx_dev_major;
    uint32_t stx_dev_minor;
    uint64_t stx_mnt_id;
    uint32_t stx_dio_mem_align;
    uint32_t stx_dio_offset_align;
    uint64_t stx_subvol;
    uint32_t stx_atomic_write_unit_min;
    uint32_t stx_atomic_write_unit_max;
    uint32_t stx_atomic_write_segments_max;
    uint32_t __spare1[1];
    uint64_t __spare3[9];
};

struct lx_ipc64_perm {
    int32_t  key;
    uint32_t uid;
    uint32_t gid;
    uint32_t cuid;
    uint32_t cgid;
    uint32_t mode;
    uint16_t seq;
    uint16_t __pad2;
    uint64_t __unused1;
    uint64_t __unused2;
};

struct lx_shmid64_ds {
    lx_ipc64_perm shm_perm;
    uint64_t shm_segsz;
    int64_t  shm_atime;
    int64_t  shm_dtime;
    int64_t  shm_ctime;
    int32_t  shm_cpid;
    int32_t  shm_lpid;
    uint64_t shm_nattch;
    uint64_t __unused4;
    uint64_t __unused5;
};

static_assert(sizeof(lx_statx) == 256, "lx_statx size mismatch");
static_assert(sizeof(lx_shmid64_ds) == 112, "lx_shmid64_ds size mismatch");

// openat2 struct
struct lx_open_how {
    uint64_t flags;
    uint64_t mode;
    uint64_t resolve;
};

struct lx_sockaddr_un {
    uint16_t sun_family;
    char sun_path[108];
};

struct lx_sigaction {
    void* sa_handler_or_sigaction;
    unsigned long sa_flags;
    void (*sa_restorer)(void);
    uint64_t sa_mask;
};

struct lx_siginfo {
    int si_signo;
    int si_errno;
    int si_code;
    int _pad;
    void* si_call_addr;
    int si_syscall;
    unsigned int si_arch;
};

struct lx_stack {
    void* ss_sp;
    int ss_flags;
    int _pad;
    size_t ss_size;
};

#if defined(__aarch64__)
struct alignas(16) lx_sigcontext {
    uint64_t fault_address;
    uint64_t regs[31];
    uint64_t sp;
    uint64_t pc;
    uint64_t pstate;
    uint8_t __reserved[4096];
};

struct lx_ucontext {
    unsigned long uc_flags;
    struct lx_ucontext* uc_link;
    struct lx_stack uc_stack;
    uint8_t uc_sigmask[128];
    struct lx_sigcontext uc_mcontext;
};
#elif defined(__x86_64__)
enum LxX86Greg {
    LX_REG_R8 = 0,
    LX_REG_R9 = 1,
    LX_REG_R10 = 2,
    LX_REG_R11 = 3,
    LX_REG_R12 = 4,
    LX_REG_R13 = 5,
    LX_REG_R14 = 6,
    LX_REG_R15 = 7,
    LX_REG_RDI = 8,
    LX_REG_RSI = 9,
    LX_REG_RBP = 10,
    LX_REG_RBX = 11,
    LX_REG_RDX = 12,
    LX_REG_RAX = 13,
    LX_REG_RCX = 14,
    LX_REG_RSP = 15,
    LX_REG_RIP = 16,
    LX_REG_EFL = 17,
    LX_REG_CSGSFS = 18,
    LX_REG_ERR = 19,
    LX_REG_TRAPNO = 20,
    LX_REG_OLDMASK = 21,
    LX_REG_CR2 = 22,
    LX_NGREG = 23,
};

struct lx_sigcontext {
    uint64_t gregs[LX_NGREG];
    void*    fpregs;
    uint64_t __reserved1[8];
};

struct lx_ucontext {
    unsigned long uc_flags;
    struct lx_ucontext* uc_link;
    struct lx_stack uc_stack;
    struct lx_sigcontext uc_mcontext;
    uint8_t uc_sigmask[8];
};

static_assert(sizeof(lx_sigcontext) == 256, "lx_sigcontext size mismatch");
static_assert(offsetof(lx_ucontext, uc_mcontext) == 40, "uc_mcontext offset mismatch");
static_assert(offsetof(lx_ucontext, uc_sigmask) == 296, "uc_sigmask offset mismatch");
#endif

struct lx_sock_filter {
    uint16_t code;
    uint8_t jt;
    uint8_t jf;
    uint32_t k;
};

struct lx_sock_fprog {
    uint16_t len;
    struct lx_sock_filter* filter;
};

// Trampoline function pointer (initialized in main.cpp before seccomp install).
using RawSyscall6Fn = long (*)(long nr, long a0, long a1, long a2, long a3, long a4, long a5);
extern RawSyscall6Fn g_trampoline_syscall6;

// Raw inline syscall used only during early bootstrap before trampoline page is mapped.
static inline long lx_bootstrap_syscall6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
#if defined(__aarch64__)
    register long x8 asm("x8") = nr;
    register long x0 asm("x0") = a0;
    register long x1 asm("x1") = a1;
    register long x2 asm("x2") = a2;
    register long x3 asm("x3") = a3;
    register long x4 asm("x4") = a4;
    register long x5 asm("x5") = a5;
    asm volatile("svc #0"
                 : "+r"(x0)
                 : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                 : "memory", "cc");
    return x0;
#elif defined(__x86_64__)
    long ret = nr;
    register long r10 asm("r10") = a3;
    register long r8  asm("r8")  = a4;
    register long r9  asm("r9")  = a5;
    asm volatile("syscall"
                 : "+a"(ret)
                 : "D"(a0), "S"(a1), "d"(a2), "r"(r10), "r"(r8), "r"(r9)
                 : "rcx", "r11", "memory");
    return ret;
#endif
}

// Always goes through fixed-VA trampoline once initialized so seccomp allows it.
static inline long lx_raw_syscall6(long nr, long a0 = 0, long a1 = 0, long a2 = 0,
                                   long a3 = 0, long a4 = 0, long a5 = 0) {
    if (g_trampoline_syscall6 != nullptr) {
        return g_trampoline_syscall6(nr, a0, a1, a2, a3, a4, a5);
    }
    return lx_bootstrap_syscall6(nr, a0, a1, a2, a3, a4, a5);
}

static inline long lx_sys_read(int fd, void* buf, size_t count) {
    return lx_raw_syscall6(NR_read, fd, (long)buf, (long)count);
}
static inline long lx_sys_write(int fd, const void* buf, size_t count) {
    return lx_raw_syscall6(NR_write, fd, (long)buf, (long)count);
}
static inline long lx_sys_openat(int dirfd, const char* path, int flags, int mode = 0) {
    return lx_raw_syscall6(NR_openat, dirfd, (long)path, flags, mode);
}
static inline long lx_sys_close(int fd) {
    return lx_raw_syscall6(NR_close, fd);
}
static inline long lx_sys_lseek(int fd, long offset, int whence) {
    return lx_raw_syscall6(NR_lseek, fd, offset, whence);
}
static inline long lx_sys_readlinkat(int dirfd, const char* path, char* buf, size_t bufsiz) {
    return lx_raw_syscall6(NR_readlinkat, dirfd, (long)path, (long)buf, (long)bufsiz);
}
static inline long lx_sys_getcwd(char* buf, size_t size) {
    return lx_raw_syscall6(NR_getcwd, (long)buf, (long)size);
}
static inline long lx_sys_chdir(const char* path) {
    return lx_raw_syscall6(NR_chdir, (long)path);
}
static inline long lx_sys_mmap(void* addr, size_t len, int prot, int flags, int fd, long off) {
    return lx_raw_syscall6(NR_mmap, (long)addr, (long)len, prot, flags, fd, off);
}
static inline long lx_sys_mprotect(void* addr, size_t len, int prot) {
    return lx_raw_syscall6(NR_mprotect, (long)addr, (long)len, prot);
}
static inline long lx_sys_munmap(void* addr, size_t len) {
    return lx_raw_syscall6(NR_munmap, (long)addr, (long)len);
}
static inline long lx_sys_getrandom(void* buf, size_t len, unsigned int flags) {
    return lx_raw_syscall6(NR_getrandom, (long)buf, (long)len, flags);
}
static inline long lx_sys_getpid() {
    return lx_raw_syscall6(NR_getpid);
}
static inline long lx_sys_fstat(int fd, lx_stat* st) {
#if defined(__x86_64__)
    return lx_raw_syscall6(NR_newfstatat, fd, reinterpret_cast<long>(""),
                           reinterpret_cast<long>(st), LX_AT_EMPTY_PATH);
#else
    return lx_raw_syscall6(NR_fstat, fd, (long)st);
#endif
}
static inline long lx_sys_ftruncate(int fd, long length) {
    return lx_raw_syscall6(NR_ftruncate, fd, length);
}
static inline long lx_sys_rt_sigaction(int sig, const lx_sigaction* act, lx_sigaction* oldact) {
    return lx_raw_syscall6(NR_rt_sigaction, sig, (long)act, (long)oldact, 8);
}
static inline void __attribute__((noreturn)) lx_sys_exit_group(int code) {
    lx_raw_syscall6(NR_exit_group, code);
    __builtin_unreachable();
}

} // namespace lx

extern "C" {
void lx_trampoline_code_start();
void lx_trampoline_code_end();
void lx_enter_guest(uint64_t entry_pc, uint64_t new_sp) __attribute__((noreturn));
void lx_clear_icache(void* start, void* end);
#if defined(__x86_64__)
void lx_rt_sigreturn(void);
#endif
void lx_self_relocate(uint64_t load_bias, const void* dynamic_section);
void lx_main(uint64_t* initial_sp) __attribute__((noreturn));
}
