#include "proc_emu.h"
#include "nostdlib_util.h"
#include "syscalls.h"

namespace lx {

namespace {

volatile uint64_t g_proc_memfd_opened = 0;

static long raw_now_us(int clock_id) {
    lx_timespec ts{};
    if (lx_raw_syscall6(NR_clock_gettime, clock_id, reinterpret_cast<long>(&ts)) != 0) {
        return 0;
    }
    return ts.tv_sec * 1000000L + ts.tv_nsec / 1000L;
}

static size_t append_str(char* buf, size_t cap, size_t pos, const char* s) {
    while (*s && pos + 1 < cap) {
        buf[pos++] = *s++;
    }
    if (cap > 0) buf[pos] = '\0';
    return pos;
}

static size_t append_uint(char* buf, size_t cap, size_t pos, uint64_t v) {
    if (pos + 1 >= cap) return pos;
    char tmp[24];
    size_t n = lx_fmt_uint(tmp, sizeof(tmp), v);
    for (size_t i = 0; i < n && pos + 1 < cap; ++i) {
        buf[pos++] = tmp[i];
    }
    buf[pos] = '\0';
    return pos;
}

static size_t append_hundredths(char* buf, size_t cap, size_t pos, uint64_t cs) {
    pos = append_uint(buf, cap, pos, cs / 100ULL);
    if (pos + 3 < cap) {
        uint64_t frac = cs % 100ULL;
        buf[pos++] = '.';
        buf[pos++] = static_cast<char>('0' + (frac / 10ULL));
        buf[pos++] = static_cast<char>('0' + (frac % 10ULL));
        buf[pos] = '\0';
    }
    return pos;
}

static long read_sys_number(const char* path) {
    long fd = lx_raw_syscall6(NR_openat, LX_AT_FDCWD, reinterpret_cast<long>(path),
                              LX_O_RDONLY | LX_O_CLOEXEC, 0);
    if (fd < 0) return -1;
    char num[24];
    long n = lx_raw_syscall6(NR_read, fd, reinterpret_cast<long>(num), sizeof(num) - 1);
    lx_raw_syscall6(NR_close, fd);
    if (n <= 0 || num[0] < '0' || num[0] > '9') return -1;
    num[n] = '\0';
    long val = 0;
    const char* p = num;
    while (*p >= '0' && *p <= '9') {
        val = val * 10L + (*p - '0');
        ++p;
    }
    return val;
}

static long cpu_asleep_us(int cpu) {
    long sum = -1;
    char path[96];
    for (int state = 0; state < 10; ++state) {
        size_t pos = 0;
        pos = append_str(path, sizeof(path), pos, "/sys/devices/system/cpu/cpu");
        pos = append_uint(path, sizeof(path), pos, static_cast<uint64_t>(cpu));
        pos = append_str(path, sizeof(path), pos, "/cpuidle/state");
        pos = append_uint(path, sizeof(path), pos, static_cast<uint64_t>(state));
        append_str(path, sizeof(path), pos, "/time");
        long v = read_sys_number(path);
        if (v < 0) break;
        sum = (sum < 0 ? 0L : sum) + v;
    }
    return sum;
}

static size_t append_cpu_line(char* buf, size_t cap, size_t pos, uint64_t used_us, uint64_t idle_us) {
    pos = append_str(buf, cap, pos, " ");
    pos = append_uint(buf, cap, pos, used_us / 10000ULL);
    pos = append_str(buf, cap, pos, " 0 0 ");
    pos = append_uint(buf, cap, pos, idle_us / 10000ULL);
    return append_str(buf, cap, pos, " 0 0 0 0 0 0\n");
}

static size_t generate_proc_stat(char* buf, size_t cap) {
    constexpr int kMaxCpus = 32;
    uint64_t used_arr[kMaxCpus];
    uint64_t idle_arr[kMaxCpus];
    uint64_t total_used = 0;
    uint64_t total_idle = 0;

    uint64_t orig_mask[16];
    uint64_t single_mask[16];
    lx_memset(orig_mask, 0, sizeof(orig_mask));
    long aff_bytes = lx_raw_syscall6(NR_sched_getaffinity, 0, sizeof(orig_mask),
                                     reinterpret_cast<long>(orig_mask));

    int cpus = 0;
    for (; cpus < kMaxCpus; ++cpus) {
        if (aff_bytes > 0) {
            lx_memset(single_mask, 0, sizeof(single_mask));
            single_mask[cpus / 64] = 1ULL << (cpus % 64);
            lx_raw_syscall6(NR_sched_setaffinity, 0, sizeof(single_mask),
                            reinterpret_cast<long>(single_mask));
        }
        long idle_us = cpu_asleep_us(cpus);
        long mono_us = raw_now_us(LX_CLOCK_MONOTONIC);
        if (idle_us < 0) break;
        uint64_t i_u = static_cast<uint64_t>(idle_us);
        uint64_t m_u = (mono_us > 0) ? static_cast<uint64_t>(mono_us) : 0ULL;
        uint64_t u_u = (m_u > i_u) ? (m_u - i_u) : 0ULL;
        used_arr[cpus] = u_u;
        idle_arr[cpus] = i_u;
        total_used += u_u;
        total_idle += i_u;
    }

    if (aff_bytes > 0) {
        lx_raw_syscall6(NR_sched_setaffinity, 0, aff_bytes, reinterpret_cast<long>(orig_mask));
    }
    if (cpus == 0) {
        if (aff_bytes > 0) {
            int max_bits = static_cast<int>(aff_bytes * 8);
            if (max_bits > kMaxCpus) max_bits = kMaxCpus;
            for (int bit = 0; bit < max_bits; ++bit) {
                if ((orig_mask[bit / 64] & (1ULL << (bit % 64))) != 0ULL) {
                    ++cpus;
                }
            }
        }
        if (cpus == 0) {
            char cpu_path[64];
            for (int c = 0; c < kMaxCpus; ++c) {
                size_t p = 0;
                p = append_str(cpu_path, sizeof(cpu_path), p, "/sys/devices/system/cpu/cpu");
                append_uint(cpu_path, sizeof(cpu_path), p, static_cast<uint64_t>(c));
                if (lx_raw_syscall6(NR_faccessat, LX_AT_FDCWD,
                                    reinterpret_cast<long>(cpu_path), LX_F_OK) != 0) {
                    break;
                }
                ++cpus;
            }
        }
        if (cpus == 0) cpus = 1;
        long raw_mono = raw_now_us(LX_CLOCK_MONOTONIC);
        uint64_t m_u = (raw_mono > 0) ? static_cast<uint64_t>(raw_mono) : 0ULL;
        for (int i = 0; i < cpus; ++i) {
            used_arr[i] = 0ULL;
            idle_arr[i] = m_u;
            total_idle += m_u;
        }
    }

    size_t pos = 0;
    pos = append_str(buf, cap, pos, "cpu ");
    pos = append_cpu_line(buf, cap, pos, total_used, total_idle);
    for (int i = 0; i < cpus; ++i) {
        pos = append_str(buf, cap, pos, "cpu");
        pos = append_uint(buf, cap, pos, static_cast<uint64_t>(i));
        pos = append_cpu_line(buf, cap, pos, used_arr[i], idle_arr[i]);
    }
    long real_us = raw_now_us(LX_CLOCK_REALTIME);
    long boot_us = raw_now_us(LX_CLOCK_BOOTTIME);
    uint64_t btime = (real_us > boot_us) ? static_cast<uint64_t>((real_us - boot_us) / 1000000L) : 0ULL;
    pos = append_str(buf, cap, pos, "intr 0\nctxt 0\nbtime ");
    pos = append_uint(buf, cap, pos, btime);
    pos = append_str(buf, cap, pos, "\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n");
    return pos;
}

static size_t generate_proc_uptime(char* buf, size_t cap) {
    long boot_us = raw_now_us(LX_CLOCK_BOOTTIME);
    uint64_t total_idle_us = 0;
    for (int c = 0; c < 32; ++c) {
        long v = cpu_asleep_us(c);
        if (v < 0) break;
        total_idle_us += static_cast<uint64_t>(v);
    }
    uint64_t boot_cs = (boot_us > 0) ? static_cast<uint64_t>(boot_us / 10000L) : 0ULL;
    uint64_t idle_cs = total_idle_us / 10000ULL;
    size_t pos = 0;
    pos = append_hundredths(buf, cap, pos, boot_cs);
    pos = append_str(buf, cap, pos, " ");
    pos = append_hundredths(buf, cap, pos, idle_cs);
    pos = append_str(buf, cap, pos, "\n");
    return pos;
}

static size_t generate_proc_loadavg(char* buf, size_t cap) {
    lx_sysinfo si{};
    if (lx_raw_syscall6(NR_sysinfo, reinterpret_cast<long>(&si)) != 0) {
        return 0;
    }
    size_t pos = 0;
    for (int i = 0; i < 3; ++i) {
        uint64_t cs = (static_cast<uint64_t>(si.loads[i]) * 100ULL) >> 16;
        pos = append_hundredths(buf, cap, pos, cs);
        pos = append_str(buf, cap, pos, " ");
    }
    pos = append_str(buf, cap, pos, "1/");
    pos = append_uint(buf, cap, pos, static_cast<uint64_t>(si.procs));
    pos = append_str(buf, cap, pos, " ");
    long pid = lx_sys_getpid();
    pos = append_uint(buf, cap, pos, pid > 0 ? static_cast<uint64_t>(pid) : 1ULL);
    pos = append_str(buf, cap, pos, "\n");
    return pos;
}

static size_t generate_proc_swaps(char* buf, size_t cap) {
    lx_sysinfo si{};
    if (lx_raw_syscall6(NR_sysinfo, reinterpret_cast<long>(&si)) != 0) {
        return 0;
    }
    size_t pos = 0;
    pos = append_str(buf, cap, pos, "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n");
    if (si.totalswap > 0 && si.mem_unit > 0) {
        lx_stat st{};
        bool has_zram = (lx_raw_syscall6(NR_newfstatat, LX_AT_FDCWD,
                                         reinterpret_cast<long>("/sys/block/zram0"),
                                         reinterpret_cast<long>(&st),
                                         LX_AT_SYMLINK_NOFOLLOW) != -LX_ENOENT);
        uint64_t unit = static_cast<uint64_t>(si.mem_unit);
        uint64_t total_kb = (static_cast<uint64_t>(si.totalswap) * unit) / 1024ULL;
        uint64_t used_raw = (si.totalswap >= si.freeswap) ? (si.totalswap - si.freeswap) : 0UL;
        uint64_t used_kb = (static_cast<uint64_t>(used_raw) * unit) / 1024ULL;
        pos = append_str(buf, cap, pos,
                         has_zram ? "/dev/zram0                              partition\t"
                                  : "/dev/swap                               partition\t");
        pos = append_uint(buf, cap, pos, total_kb);
        pos = append_str(buf, cap, pos, "\t\t");
        pos = append_uint(buf, cap, pos, used_kb);
        pos = append_str(buf, cap, pos, "\t\t-2\n");
    }
    return pos;
}

static size_t generate_for_name(const char* name, char* buf, size_t cap) {
    if (lx_strcmp(name, "stat") == 0)    return generate_proc_stat(buf, cap);
    if (lx_strcmp(name, "uptime") == 0)  return generate_proc_uptime(buf, cap);
    if (lx_strcmp(name, "loadavg") == 0) return generate_proc_loadavg(buf, cap);
    if (lx_strcmp(name, "swaps") == 0)   return generate_proc_swaps(buf, cap);
    return 0;
}

static bool write_all_pwrite(int fd, const char* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        long w = lx_raw_syscall6(NR_pwrite64, fd, reinterpret_cast<long>(buf + off),
                                 static_cast<long>(len - off), static_cast<long>(off));
        if (w <= 0) return false;
        off += static_cast<size_t>(w);
    }
    return true;
}

} // namespace

bool proc_emu_has_opened() {
    return lx_atomic_load_acq64(&g_proc_memfd_opened) != 0ULL;
}

long proc_emu_try_open(const char* host_path, int flags, char* out_buf, size_t out_cap) {
    if (!host_path || !out_buf || out_cap < 256) return -LX_EACCES;
    if ((flags & LX_O_ACCMODE) != LX_O_RDONLY) return -LX_EACCES;
    if (!lx_starts_with(host_path, "/proc/")) return -LX_EACCES;

    const char* name = host_path + 6;
    size_t n = generate_for_name(name, out_buf, out_cap);
    if (n == 0) return -LX_EACCES;

    char mname[32];
    size_t mpos = 0;
    mpos = append_str(mname, sizeof(mname), mpos, "proc-");
    append_str(mname, sizeof(mname), mpos, name);

    unsigned int mflags = (flags & LX_O_CLOEXEC) ? LX_MFD_CLOEXEC : 0U;
    long fd = lx_raw_syscall6(NR_memfd_create, reinterpret_cast<long>(mname), mflags);
    if (fd < 0) return -LX_EACCES;

    if (!write_all_pwrite(static_cast<int>(fd), out_buf, n)) {
        lx_raw_syscall6(NR_close, fd);
        return -LX_EACCES;
    }
    lx_atomic_store_rel64(&g_proc_memfd_opened, 1ULL);
    return fd;
}

long proc_emu_try_reopen_memfd(const char* host_path, int flags) {
    if (!host_path || !lx_starts_with(host_path, "/proc/")) return -LX_EACCES;
    const char* p = host_path + 6;

    if (lx_starts_with(p, "self/")) {
        p += 5;
    } else if (lx_starts_with(p, "thread-self/")) {
        p += 12;
    } else {
        long pid_val = 0;
        if (*p < '0' || *p > '9') return -LX_EACCES;
        while (*p >= '0' && *p <= '9') {
            pid_val = pid_val * 10L + (*p - '0');
            ++p;
        }
        if (*p != '/' || pid_val != lx_sys_getpid()) return -LX_EACCES;
        ++p;
    }

    if (!lx_starts_with(p, "fd/")) return -LX_EACCES;
    p += 3;
    if (*p < '0' || *p > '9') return -LX_EACCES;

    long fd = 0;
    while (*p >= '0' && *p <= '9') {
        fd = fd * 10L + (*p - '0');
        if (fd >= (1L << 20)) return -LX_EACCES;
        ++p;
    }
    if (*p != '\0') return -LX_EACCES;

    char link[64];
    long n = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, reinterpret_cast<long>(host_path),
                             reinterpret_cast<long>(link), sizeof(link) - 1);
    if (n <= 0) return -LX_EACCES;
    link[n] = '\0';

    if (!lx_starts_with(link, "/memfd:")) return -LX_EACCES;
    // Let Chromium's own read-only memfd probe observe EACCES natively.
    if (lx_starts_with(link, "/memfd:shared-memory-region")) return -LX_EACCES;

    int dup_cmd = (flags & LX_O_CLOEXEC) ? LX_F_DUPFD_CLOEXEC : LX_F_DUPFD;
    return lx_raw_syscall6(NR_fcntl, fd, dup_cmd, 0);
}

void proc_emu_on_rewind(int fd, char* out_buf, size_t out_cap) {
    if (fd < 0 || !out_buf || out_cap < 256) return;
    if (!proc_emu_has_opened()) return;

    char fd_path[40];
    size_t fp = 0;
    fp = append_str(fd_path, sizeof(fd_path), fp, "/proc/self/fd/");
    append_uint(fd_path, sizeof(fd_path), fp, static_cast<uint64_t>(fd));

    char link[64];
    long ln = lx_raw_syscall6(NR_readlinkat, LX_AT_FDCWD, reinterpret_cast<long>(fd_path),
                              reinterpret_cast<long>(link), sizeof(link) - 1);
    if (ln <= 0) return;
    link[ln] = '\0';

    if (!lx_starts_with(link, "/memfd:proc-")) return;
    char* name = link + 12;
    for (char* c = name; *c; ++c) {
        if (*c == ' ') {
            *c = '\0';
            break;
        }
    }

    size_t n = generate_for_name(name, out_buf, out_cap);
    if (n > 0) {
        write_all_pwrite(fd, out_buf, n);
        lx_raw_syscall6(NR_ftruncate, fd, static_cast<long>(n));
    }
}

} // namespace lx
