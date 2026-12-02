/*
 * ca_sandbox.c — Zero-dependency aarch64 LD_PRELOAD guard for Debian 13 PRoot guest.
 *
 * Compiled with `-shared -fPIC -nostdlib -fno-builtin` so it has ZERO DT_NEEDED
 * dependencies and loads cleanly into any glibc (Debian) or musl dynamic binary inside PRoot.
 *
 * Controls (streamed lazily from /proc/self/environ without size cap):
 *   CA_SB_WRITE_ROOTS=/root/workspace/demo:/tmp   Allowed writable guest prefixes (empty = unrestricted)
 *   CA_SB_NET_MODE=offline|proxy|allow            Network enforcement mode
 *   CA_SB_ALLOW_LOOPBACK=1                        Allow 127.0.0.1 / ::1 in offline & proxy modes
 */
#include <stdarg.h>
#include <stdint.h>
#include <stddef.h>

/* Linux aarch64 (asm-generic) syscall numbers */
#define NR_getcwd     17
#define NR_mknodat    33
#define NR_mkdirat    34
#define NR_unlinkat   35
#define NR_symlinkat  36
#define NR_linkat     37
#define NR_truncate   45
#define NR_ftruncate  46
#define NR_fchmodat   53
#define NR_fchownat   54
#define NR_openat     56
#define NR_close      57
#define NR_read       63
#define NR_readlinkat 78
#define NR_connect    203
#define NR_sendto     206
#define NR_sendmsg    211
#define NR_sendmmsg   269
#define NR_renameat2  276
#define NR_fchmodat2  452

#define AT_FDCWD            (-100)
#define AT_SYMLINK_NOFOLLOW 0x100
#define AT_REMOVEDIR        0x200
#define AT_SYMLINK_FOLLOW   0x400

/* Linux aarch64 open flags (note ARM/aarch64 O_DIRECTORY / O_NOFOLLOW values) */
#define O_RDONLY      0
#define O_WRONLY      1
#define O_RDWR        2
#define O_CREAT       00000100
#define O_TRUNC       00001000
#define O_APPEND      00002000
#define O_DIRECTORY   00040000
#define O_NOFOLLOW    00100000
#define O_TMPFILE     (020000000 | O_DIRECTORY)

#define ENOENT        2
#define EINTR         4
#define EACCES        13
#define ENOTDIR       20
#define EISDIR        21
#define EINVAL        22
#define EROFS         30
#define ENOSYS        38
#define EOPNOTSUPP    95

#define AF_UNIX       1
#define AF_INET       2
#define AF_INET6      10
#define AF_NETLINK    16

#define CA_PATH_MAX     4096
#define CA_MAX_SYMLINKS 40

struct ca_sockaddr {
    uint16_t sa_family;
    char sa_data[14];
};

struct ca_sockaddr_in {
    uint16_t sin_family;
    uint16_t sin_port;
    uint32_t sin_addr;
    uint8_t sin_zero[8];
};

struct ca_sockaddr_in6 {
    uint16_t sin6_family;
    uint16_t sin6_port;
    uint32_t sin6_flowinfo;
    uint8_t sin6_addr[16];
    uint32_t sin6_scope_id;
};

struct ca_msghdr {
    void *msg_name;
    uint32_t msg_namelen;
    uint32_t _pad0;
    void *msg_iov;
    size_t msg_iovlen;
    void *msg_control;
    size_t msg_controllen;
    int msg_flags;
    int _pad1;
};

struct ca_mmsghdr {
    struct ca_msghdr msg_hdr;
    unsigned int msg_len;
    unsigned int _pad;
};

_Static_assert(sizeof(struct ca_msghdr) == 56, "aarch64 msghdr ABI mismatch");
_Static_assert(sizeof(struct ca_mmsghdr) == 64, "aarch64 mmsghdr ABI mismatch");

/* Weakly binds to glibc/musl's __errno_location when loaded into guest binaries */
__attribute__((weak)) extern int *__errno_location(void);

#ifndef CA_SANDBOX_HOST_TEST
static inline long raw_syscall6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
}
#else
extern long ca_test_syscall6(long nr, long a0, long a1, long a2, long a3, long a4, long a5);
static inline long raw_syscall6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    return ca_test_syscall6(nr, a0, a1, a2, a3, a4, a5);
}
#endif

static inline long set_errno_and_fail_long(int err) {
    if (__errno_location) {
        *__errno_location() = err;
    }
    return -1;
}

static inline int set_errno_and_fail(int err) {
    return (int)set_errno_and_fail_long(err);
}

static inline long finish_syscall_long(long ret) {
    if (ret < 0 && ret >= -4095) {
        return set_errno_and_fail_long((int)(-ret));
    }
    return ret;
}

static inline int finish_syscall(long ret) {
    return (int)finish_syscall_long(ret);
}

static size_t ca_strlen(const char *s) {
    size_t n = 0;
    while (s && s[n]) n++;
    return n;
}

static size_t ca_strnlen(const char *s, size_t max_len) {
    size_t n = 0;
    while (s && n < max_len && s[n]) n++;
    return n;
}

static int ca_strncmp(const char *a, const char *b, size_t n) {
    for (size_t i = 0; i < n; i++) {
        unsigned char ca = (unsigned char)a[i];
        unsigned char cb = (unsigned char)b[i];
        if (ca != cb || ca == 0) return (int)ca - (int)cb;
    }
    return 0;
}

static int ca_strcmp(const char *a, const char *b) {
    size_t i = 0;
    while (a[i] && b[i] && a[i] == b[i]) i++;
    return (unsigned char)a[i] - (unsigned char)b[i];
}

static void ca_copy_bytes(char *dst, const char *src, size_t n) {
    for (size_t i = 0; i < n; i++) {
        dst[i] = src[i];
    }
}

/* Cached config streamed once from /proc/self/environ (thread-safe atomic init) */
static int g_load_state = 0; /* 0 = uninit, 1 = loading, 2 = ready */
static int g_config_failed = 0;
static char g_write_roots[CA_PATH_MAX];
static int g_net_mode = 0; /* 0 = allow, 1 = proxy, 2 = offline */
static int g_allow_loopback = 1;

static void apply_env_entry(const char *entry, size_t len, int overflowed) {
    if (len >= 18 && ca_strncmp(entry, "CA_SB_WRITE_ROOTS=", 18) == 0) {
        if (overflowed) {
            g_config_failed = 1;
            return;
        }
        const char *val = entry + 18;
        size_t val_len = len - 18;
        if (val_len >= sizeof(g_write_roots)) {
            g_config_failed = 1;
            return;
        }
        ca_copy_bytes(g_write_roots, val, val_len);
        g_write_roots[val_len] = '\0';
    } else if (len >= 15 && ca_strncmp(entry, "CA_SB_NET_MODE=", 15) == 0) {
        if (overflowed) {
            g_config_failed = 1;
            return;
        }
        const char *val = entry + 15;
        if (ca_strcmp(val, "offline") == 0) g_net_mode = 2;
        else if (ca_strcmp(val, "proxy") == 0) g_net_mode = 1;
        else if (ca_strcmp(val, "allow") == 0 || val[0] == '\0') g_net_mode = 0;
        else g_config_failed = 1;
    } else if (len >= 21 && ca_strncmp(entry, "CA_SB_ALLOW_LOOPBACK=", 21) == 0) {
        if (overflowed) {
            g_config_failed = 1;
            return;
        }
        g_allow_loopback = (entry[21] != '0');
    }
}

static void load_config_once(void) {
    if (__atomic_load_n(&g_load_state, __ATOMIC_ACQUIRE) == 2) return;

    int expected = 0;
    if (!__atomic_compare_exchange_n(&g_load_state, &expected, 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        while (__atomic_load_n(&g_load_state, __ATOMIC_ACQUIRE) != 2) {
            __asm__ volatile("yield" ::: "memory");
        }
        return;
    }

    long fd = raw_syscall6(NR_openat, AT_FDCWD, (long)"/proc/self/environ", O_RDONLY, 0, 0, 0);
    if (fd < 0) {
        g_config_failed = 1;
        __atomic_store_n(&g_load_state, 2, __ATOMIC_RELEASE);
        return;
    }

    char read_buf[2048];
    char entry_buf[CA_PATH_MAX];
    size_t entry_len = 0;
    int entry_overflow = 0;

    for (;;) {
        long n = raw_syscall6(NR_read, fd, (long)read_buf, (long)sizeof(read_buf), 0, 0, 0);
        if (n < 0) {
            if (n == -EINTR) continue;
            g_config_failed = 1;
            break;
        }
        if (n == 0) break;

        for (long i = 0; i < n; i++) {
            char c = read_buf[i];
            if (c == '\0') {
                entry_buf[entry_len] = '\0';
                if (entry_len > 0) {
                    apply_env_entry(entry_buf, entry_len, entry_overflow);
                }
                entry_len = 0;
                entry_overflow = 0;
            } else if (entry_len < sizeof(entry_buf) - 1) {
                entry_buf[entry_len++] = c;
            } else {
                entry_overflow = 1;
            }
        }
    }
    if (entry_len > 0) {
        entry_buf[entry_len] = '\0';
        apply_env_entry(entry_buf, entry_len, entry_overflow);
    }

    raw_syscall6(NR_close, fd, 0, 0, 0, 0, 0);
    __atomic_store_n(&g_load_state, 2, __ATOMIC_RELEASE);
}

/* Normalizes a POSIX path (resolves `.` and `..`). Returns 0 on success, -1 on truncation/error. */
static int normalize_path(const char *raw, char *out, size_t out_cap) {
    if (!raw || out_cap < 2) return -1;
    size_t out_len = 0;
    out[out_len++] = '/';

    size_t i = 0;
    while (raw[i]) {
        while (raw[i] == '/') i++;
        if (!raw[i]) break;
        size_t start = i;
        while (raw[i] && raw[i] != '/') i++;
        size_t seg_len = i - start;

        if (seg_len == 1 && raw[start] == '.') {
            continue;
        }
        if (seg_len == 2 && raw[start] == '.' && raw[start + 1] == '.') {
            if (out_len > 1) {
                out_len--;
                while (out_len > 1 && out[out_len - 1] != '/') out_len--;
            }
            continue;
        }
        if (out_len > 1 && out[out_len - 1] != '/') {
            if (out_len >= out_cap - 1) return -1;
            out[out_len++] = '/';
        }
        if (seg_len >= out_cap - out_len) return -1;
        for (size_t k = 0; k < seg_len; k++) {
            out[out_len++] = raw[start + k];
        }
    }
    if (out_len > 1 && out[out_len - 1] == '/') out_len--;
    out[out_len] = '\0';
    return 0;
}

static void uint_to_str(unsigned int v, char *out) {
    char tmp[16];
    int n = 0;
    if (v == 0) {
        out[0] = '0';
        out[1] = '\0';
        return;
    }
    while (v > 0 && n < 15) {
        tmp[n++] = (char)('0' + (v % 10));
        v /= 10;
    }
    for (int i = 0; i < n; i++) out[i] = tmp[n - 1 - i];
    out[n] = '\0';
}

static void build_proc_fd_path(int fd, char *out) {
    static const char prefix[] = "/proc/self/fd/";
    ca_copy_bytes(out, prefix, 14);
    uint_to_str((unsigned int)fd, out + 14);
}

/* Builds unnormalized absolute path from dirfd + path. Returns 0 on success, -1 on error/overflow. */
static int build_unnormalized_abs_path(int dirfd, const char *path, char *out, size_t out_cap) {
    if (!path || !*path || out_cap < 2) return -1;
    size_t plen = ca_strnlen(path, CA_PATH_MAX);
    if (plen == 0 || plen >= CA_PATH_MAX) return -1;

    if (path[0] == '/') {
        if (plen >= out_cap) return -1;
        ca_copy_bytes(out, path, plen + 1);
        return 0;
    }

    char base[CA_PATH_MAX];
    if (dirfd == AT_FDCWD) {
        long r = raw_syscall6(NR_getcwd, (long)base, (long)sizeof(base), 0, 0, 0, 0);
        if (r <= 0 || (size_t)r > sizeof(base)) return -1;
        base[sizeof(base) - 1] = '\0';
    } else if (dirfd >= 0) {
        char link_path[48];
        build_proc_fd_path(dirfd, link_path);
        long r = raw_syscall6(NR_readlinkat, AT_FDCWD, (long)link_path, (long)base, (long)(sizeof(base) - 1), 0, 0);
        if (r <= 0 || (size_t)r >= sizeof(base) - 1) return -1;
        base[r] = '\0';
    } else {
        return -1;
    }

    size_t blen = ca_strnlen(base, CA_PATH_MAX);
    if (blen == 0 || blen >= CA_PATH_MAX || base[0] != '/') return -1;
    size_t need_slash = (base[blen - 1] != '/') ? 1U : 0U;
    if (blen + need_slash + plen >= out_cap) return -1;

    size_t pos = 0;
    ca_copy_bytes(out, base, blen);
    pos += blen;
    if (need_slash) out[pos++] = '/';
    ca_copy_bytes(out + pos, path, plen);
    pos += plen;
    out[pos] = '\0';
    return 0;
}

static int has_prefix(const char *path, const char *prefix, size_t prefix_len) {
    if (prefix_len == 0) return 0;
    if (prefix_len == 1 && prefix[0] == '/') return 1;
    if (ca_strncmp(path, prefix, prefix_len) != 0) return 0;
    return path[prefix_len] == '\0' || path[prefix_len] == '/';
}

static int is_digits_segment(const char *s, size_t *pos_io) {
    size_t start = *pos_io;
    size_t i = start;
    while (s[i] >= '0' && s[i] <= '9') i++;
    if (i == start) return 0;
    *pos_io = i;
    return 1;
}

/* Matches /proc/<digits>/fd/<digits> and /proc/<digits>/task/<digits>/fd/<digits>. */
static int is_proc_pid_fd_path(const char *norm) {
    if (ca_strncmp(norm, "/proc/", 6) != 0) return 0;
    size_t i = 6;
    if (!is_digits_segment(norm, &i)) return 0;
    if (norm[i] != '/') return 0;
    i++;
    if (ca_strncmp(norm + i, "task/", 5) == 0) {
        i += 5;
        if (!is_digits_segment(norm, &i)) return 0;
        if (norm[i] != '/') return 0;
        i++;
    }
    if (ca_strncmp(norm + i, "fd/", 3) != 0) return 0;
    i += 3;
    if (!is_digits_segment(norm, &i)) return 0;
    return norm[i] == '\0';
}

static int is_fd_link_path(const char *norm) {
    return ca_strcmp(norm, "/dev/stdin") == 0 ||
           ca_strcmp(norm, "/dev/stdout") == 0 ||
           ca_strcmp(norm, "/dev/stderr") == 0 ||
           has_prefix(norm, "/dev/fd", 7) ||
           has_prefix(norm, "/proc/self/fd", 13) ||
           has_prefix(norm, "/proc/thread-self/fd", 20) ||
           is_proc_pid_fd_path(norm);
}

/* Detects Linux kernel pseudo-FD readlink targets such as "pipe:[123]", "socket:[456]", "anon_inode:[...]" */
static int is_kernel_pseudo_fd_target(const char *target) {
    if (!target || target[0] == '\0' || target[0] == '/') return 0;
    int has_colon = 0;
    for (size_t i = 0; target[i] != '\0'; i++) {
        if (target[i] == '/') return 0;
        if (target[i] == ':') has_colon = 1;
    }
    return has_colon;
}

/*
 * Strict POSIX left-to-right canonical resolver without premature lexical `..` collapse.
 * Expands every intermediate symlink against the already-canonicalized prefix BEFORE processing `..`;
 * resolves the final component iff `follow_final` is non-zero or the path has a trailing slash.
 * Non-existent trailing components are preserved cleanly for O_CREAT / mkdirat / rename targets.
 * Returns 0 on success, -1 on symlink loop, unreadable link, or buffer overflow (fail closed).
 */
static int resolve_canonical_path(int dirfd, const char *path, char *out, size_t out_cap, int follow_final) {
    char pending[CA_PATH_MAX];
    char linkbuf[CA_PATH_MAX];
    char combined[CA_PATH_MAX];

    if (build_unnormalized_abs_path(dirfd, path, pending, sizeof(pending)) != 0) {
        return -1;
    }
    if (out_cap < 2) return -1;

    out[0] = '/';
    out[1] = '\0';
    size_t rlen = 1;
    size_t ppos = 0;
    int symlinks = 0;

    while (pending[ppos] != '\0') {
        while (pending[ppos] == '/') ppos++;
        if (pending[ppos] == '\0') break;

        size_t seg_start = ppos;
        while (pending[ppos] != '\0' && pending[ppos] != '/') ppos++;
        size_t seg_len = ppos - seg_start;

        size_t peek = ppos;
        while (pending[peek] == '/') peek++;
        int has_trailing_slash = (pending[ppos] == '/');
        int is_last = (pending[peek] == '\0');

        if (seg_len == 1 && pending[seg_start] == '.') {
            continue;
        }
        if (seg_len == 2 && pending[seg_start] == '.' && pending[seg_start + 1] == '.') {
            if (rlen > 1) {
                while (rlen > 1 && out[rlen - 1] != '/') rlen--;
                if (rlen > 1) rlen--;
                out[rlen] = '\0';
            }
            continue;
        }

        size_t prev_rlen = rlen;
        if (rlen > 1) {
            if (rlen + 1 >= out_cap) return -1;
            out[rlen++] = '/';
        }
        if (rlen + seg_len >= out_cap) return -1;
        ca_copy_bytes(out + rlen, pending + seg_start, seg_len);
        rlen += seg_len;
        out[rlen] = '\0';

        int should_follow = !is_last || follow_final || has_trailing_slash;
        if (!should_follow) {
            break;
        }

        long r = raw_syscall6(NR_readlinkat, AT_FDCWD, (long)out, (long)linkbuf, (long)(sizeof(linkbuf) - 1), 0, 0);
        if (r > 0) {
            if ((size_t)r >= sizeof(linkbuf) - 1) return -1;
            linkbuf[r] = '\0';

            /* Preserve terminal FD links backed by kernel pipes/sockets (e.g. /dev/stderr -> /proc/<pid>/fd/2 -> pipe:[...]) */
            if (is_last && !has_trailing_slash && is_fd_link_path(out) && is_kernel_pseudo_fd_target(linkbuf)) {
                break;
            }
            if (++symlinks > CA_MAX_SYMLINKS) return -1;

            const char *tail = pending + ppos;
            size_t tail_len = ca_strlen(tail);
            size_t link_len = (size_t)r;
            if (link_len + tail_len >= sizeof(combined)) return -1;

            ca_copy_bytes(combined, linkbuf, link_len);
            if (tail_len > 0) {
                ca_copy_bytes(combined + link_len, tail, tail_len);
            }
            combined[link_len + tail_len] = '\0';
            ca_copy_bytes(pending, combined, link_len + tail_len + 1);
            ppos = 0;

            if (linkbuf[0] == '/') {
                out[0] = '/';
                out[1] = '\0';
                rlen = 1;
            } else {
                rlen = prev_rlen;
                out[rlen] = '\0';
            }
        } else if (r == 0) {
            return -1;
        } else if (r != -EINVAL && r != -ENOENT && r != -ENOTDIR) {
            return -1;
        }
    }
    return 0;
}

static int is_safe_device_path(const char *norm) {
    return ca_strcmp(norm, "/dev/null") == 0 ||
           ca_strcmp(norm, "/dev/zero") == 0 ||
           ca_strcmp(norm, "/dev/full") == 0 ||
           ca_strcmp(norm, "/dev/tty") == 0 ||
           ca_strcmp(norm, "/dev/ptmx") == 0 ||
           ca_strcmp(norm, "/dev/stdin") == 0 ||
           ca_strcmp(norm, "/dev/stdout") == 0 ||
           ca_strcmp(norm, "/dev/stderr") == 0 ||
           has_prefix(norm, "/dev/pts", 8) ||
           has_prefix(norm, "/dev/fd", 7) ||
           has_prefix(norm, "/proc/self/fd", 13) ||
           has_prefix(norm, "/proc/thread-self/fd", 20) ||
           is_proc_pid_fd_path(norm);
}

static int is_norm_path_in_roots(const char *norm, int allow_safe_devices) {
    if (allow_safe_devices && is_safe_device_path(norm)) return 1;

    const char *p = g_write_roots;
    while (*p) {
        while (*p == ':') p++;
        if (!*p) break;
        const char *start = p;
        while (*p && *p != ':') p++;
        size_t len = (size_t)(p - start);
        while (len > 1 && start[len - 1] == '/') len--;
        if (has_prefix(norm, start, len)) return 1;
    }
    return 0;
}

static int is_write_allowed(int dirfd, const char *path, int follow_final, int allow_safe_devices) {
    load_config_once();
    if (g_config_failed) return 0;
    if (g_write_roots[0] == '\0') return 1; /* Unrestricted */
    if (!path || !*path) return 0;

    char norm[CA_PATH_MAX];
    if (resolve_canonical_path(dirfd, path, norm, sizeof(norm), follow_final) != 0) {
        return 0;
    }
    return is_norm_path_in_roots(norm, allow_safe_devices);
}

static int is_write_allowed_fd(int fd) {
    load_config_once();
    if (g_config_failed) return 0;
    if (g_write_roots[0] == '\0') return 1;
    if (fd < 0) return 0;

    char link_path[48];
    build_proc_fd_path(fd, link_path);
    char target[CA_PATH_MAX];
    long r = raw_syscall6(NR_readlinkat, AT_FDCWD, (long)link_path, (long)target, (long)(sizeof(target) - 1), 0, 0);
    if (r <= 0 || (size_t)r >= sizeof(target) - 1) return 0;
    target[r] = '\0';

    /* Pipes, sockets, anon_inodes, and memfds are not host filesystem paths outside write roots */
    if (target[0] != '/' || ca_strncmp(target, "/memfd:", 7) == 0) {
        return 1;
    }

    /* Strip Linux's " (deleted)" suffix for unlinked open temp files before prefix check */
    size_t tlen = (size_t)r;
    if (tlen > 10 && ca_strcmp(target + tlen - 10, " (deleted)") == 0) {
        target[tlen - 10] = '\0';
    }

    char norm[CA_PATH_MAX];
    if (normalize_path(target, norm, sizeof(norm)) != 0) return 0;
    return is_norm_path_in_roots(norm, 1);
}

static int is_loopback_addr(const struct ca_sockaddr *addr, unsigned int addrlen) {
    if (!addr || addrlen < sizeof(uint16_t)) return 0;
    if (addr->sa_family == AF_INET && addrlen >= sizeof(struct ca_sockaddr_in)) {
        const struct ca_sockaddr_in *in = (const struct ca_sockaddr_in *)addr;
        const uint8_t *octets = (const uint8_t *)&in->sin_addr;
        return octets[0] == 127U;
    }
    if (addr->sa_family == AF_INET6 && addrlen >= sizeof(struct ca_sockaddr_in6)) {
        const struct ca_sockaddr_in6 *in6 = (const struct ca_sockaddr_in6 *)addr;
        /* ::1 */
        int is_v6_lo = 1;
        for (int i = 0; i < 15; i++) {
            if (in6->sin6_addr[i] != 0) { is_v6_lo = 0; break; }
        }
        if (is_v6_lo && in6->sin6_addr[15] == 1) return 1;
        /* IPv4-mapped ::ffff:127.x.x.x */
        int is_v4_mapped = 1;
        for (int i = 0; i < 10; i++) {
            if (in6->sin6_addr[i] != 0) { is_v4_mapped = 0; break; }
        }
        if (is_v4_mapped && in6->sin6_addr[10] == 0xFF && in6->sin6_addr[11] == 0xFF && in6->sin6_addr[12] == 127) {
            return 1;
        }
    }
    return 0;
}

static int is_net_addr_allowed(const struct ca_sockaddr *addr, unsigned int addrlen) {
    load_config_once();
    if (!addr || addrlen < sizeof(uint16_t)) return 1; /* Let kernel validate invalid args */
    uint16_t fam = addr->sa_family;
    if (fam != AF_INET && fam != AF_INET6) return 1;
    if (g_config_failed) return 0;
    if (g_net_mode == 0) return 1;
    return (g_allow_loopback && is_loopback_addr(addr, addrlen)) ? 1 : 0;
}

/* ==================== Interposed Network Syscalls ==================== */

int connect(int sockfd, const struct ca_sockaddr *addr, unsigned int addrlen) {
    if (!is_net_addr_allowed(addr, addrlen)) {
        return set_errno_and_fail(EACCES);
    }
    return finish_syscall(raw_syscall6(NR_connect, sockfd, (long)addr, addrlen, 0, 0, 0));
}

int __connect(int sockfd, const struct ca_sockaddr *addr, unsigned int addrlen) {
    return connect(sockfd, addr, addrlen);
}

long sendto(int sockfd, const void *buf, size_t len, int flags,
            const struct ca_sockaddr *dest_addr, unsigned int addrlen) {
    if (dest_addr != NULL && !is_net_addr_allowed(dest_addr, addrlen)) {
        return set_errno_and_fail_long(EACCES);
    }
    return finish_syscall_long(raw_syscall6(NR_sendto, sockfd, (long)buf, (long)len, flags, (long)dest_addr, addrlen));
}

long sendmsg(int sockfd, const struct ca_msghdr *msg, int flags) {
    if (msg != NULL && msg->msg_name != NULL && msg->msg_namelen > 0) {
        if (!is_net_addr_allowed((const struct ca_sockaddr *)msg->msg_name, msg->msg_namelen)) {
            return set_errno_and_fail_long(EACCES);
        }
    }
    return finish_syscall_long(raw_syscall6(NR_sendmsg, sockfd, (long)msg, flags, 0, 0, 0));
}

int sendmmsg(int sockfd, struct ca_mmsghdr *msgvec, unsigned int vlen, int flags) {
    unsigned int capped = vlen > 1024U ? 1024U : vlen;
    if (msgvec != NULL) {
        for (unsigned int i = 0; i < capped; i++) {
            const struct ca_msghdr *m = &msgvec[i].msg_hdr;
            if (m->msg_name != NULL && m->msg_namelen > 0) {
                if (!is_net_addr_allowed((const struct ca_sockaddr *)m->msg_name, m->msg_namelen)) {
                    return set_errno_and_fail(EACCES);
                }
            }
        }
    }
    return finish_syscall(raw_syscall6(NR_sendmmsg, sockfd, (long)msgvec, capped, flags, 0, 0));
}

/* ==================== Interposed Filesystem Write Syscalls ==================== */

static int open_flags_write(int flags) {
    return ((flags & 3) != O_RDONLY) || (flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0;
}

static int do_openat(int dirfd, const char *pathname, int flags, unsigned int mode) {
    if (open_flags_write(flags)) {
        int follow_final = (flags & O_NOFOLLOW) == 0;
        if (!is_write_allowed(dirfd, pathname, follow_final, 1)) {
            return set_errno_and_fail(EROFS);
        }
    }
    return finish_syscall(raw_syscall6(NR_openat, dirfd, (long)pathname, flags, mode, 0, 0));
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    unsigned int mode = 0;
    if ((flags & O_CREAT) || ((flags & O_TMPFILE) == O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return do_openat(dirfd, pathname, flags, mode);
}

int openat64(int dirfd, const char *pathname, int flags, ...) {
    unsigned int mode = 0;
    if ((flags & O_CREAT) || ((flags & O_TMPFILE) == O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return do_openat(dirfd, pathname, flags, mode);
}

int __openat_2(int dirfd, const char *pathname, int flags) {
    return do_openat(dirfd, pathname, flags, 0);
}

int __openat64_2(int dirfd, const char *pathname, int flags) {
    return do_openat(dirfd, pathname, flags, 0);
}

int open(const char *pathname, int flags, ...) {
    unsigned int mode = 0;
    if ((flags & O_CREAT) || ((flags & O_TMPFILE) == O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return do_openat(AT_FDCWD, pathname, flags, mode);
}

int open64(const char *pathname, int flags, ...) {
    unsigned int mode = 0;
    if ((flags & O_CREAT) || ((flags & O_TMPFILE) == O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return do_openat(AT_FDCWD, pathname, flags, mode);
}

int __open_2(const char *pathname, int flags) {
    return do_openat(AT_FDCWD, pathname, flags, 0);
}

int __open64_2(const char *pathname, int flags) {
    return do_openat(AT_FDCWD, pathname, flags, 0);
}

int creat(const char *pathname, unsigned int mode) {
    return do_openat(AT_FDCWD, pathname, O_WRONLY | O_CREAT | O_TRUNC, mode);
}

int creat64(const char *pathname, unsigned int mode) {
    return creat(pathname, mode);
}

int unlinkat(int dirfd, const char *pathname, int flags) {
    if (!is_write_allowed(dirfd, pathname, 0, 0)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_unlinkat, dirfd, (long)pathname, flags, 0, 0, 0));
}

int unlink(const char *pathname) {
    return unlinkat(AT_FDCWD, pathname, 0);
}

int rmdir(const char *pathname) {
    return unlinkat(AT_FDCWD, pathname, AT_REMOVEDIR);
}

int remove(const char *pathname) {
    if (!is_write_allowed(AT_FDCWD, pathname, 0, 0)) return set_errno_and_fail(EROFS);
    long r = raw_syscall6(NR_unlinkat, AT_FDCWD, (long)pathname, 0, 0, 0, 0);
    if (r == -EISDIR) {
        r = raw_syscall6(NR_unlinkat, AT_FDCWD, (long)pathname, AT_REMOVEDIR, 0, 0, 0);
    }
    return finish_syscall(r);
}

int mkdirat(int dirfd, const char *pathname, unsigned int mode) {
    if (!is_write_allowed(dirfd, pathname, 0, 0)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_mkdirat, dirfd, (long)pathname, mode, 0, 0, 0));
}

int mkdir(const char *pathname, unsigned int mode) {
    return mkdirat(AT_FDCWD, pathname, mode);
}

int symlinkat(const char *target, int newdirfd, const char *linkpath) {
    if (!is_write_allowed(newdirfd, linkpath, 0, 0)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_symlinkat, (long)target, newdirfd, (long)linkpath, 0, 0, 0));
}

int symlink(const char *target, const char *linkpath) {
    return symlinkat(target, AT_FDCWD, linkpath);
}

int linkat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, int flags) {
    int follow_old = (flags & AT_SYMLINK_FOLLOW) != 0;
    if (!is_write_allowed(olddirfd, oldpath, follow_old, 0) || !is_write_allowed(newdirfd, newpath, 0, 0)) {
        return set_errno_and_fail(EROFS);
    }
    return finish_syscall(raw_syscall6(NR_linkat, olddirfd, (long)oldpath, newdirfd, (long)newpath, flags, 0));
}

int link(const char *oldpath, const char *newpath) {
    return linkat(AT_FDCWD, oldpath, AT_FDCWD, newpath, 0);
}

int renameat2(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags) {
    if (!is_write_allowed(olddirfd, oldpath, 0, 0) || !is_write_allowed(newdirfd, newpath, 0, 0)) {
        return set_errno_and_fail(EROFS);
    }
    return finish_syscall(raw_syscall6(NR_renameat2, olddirfd, (long)oldpath, newdirfd, (long)newpath, flags, 0));
}

int renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    return renameat2(olddirfd, oldpath, newdirfd, newpath, 0);
}

int rename(const char *oldpath, const char *newpath) {
    return renameat2(AT_FDCWD, oldpath, AT_FDCWD, newpath, 0);
}

int truncate(const char *path, long length) {
    if (!is_write_allowed(AT_FDCWD, path, 1, 1)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_truncate, (long)path, length, 0, 0, 0, 0));
}

int truncate64(const char *path, long length) {
    return truncate(path, length);
}

int ftruncate(int fd, long length) {
    if (!is_write_allowed_fd(fd)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_ftruncate, fd, length, 0, 0, 0, 0));
}

int ftruncate64(int fd, long length) {
    return ftruncate(fd, length);
}

int fchmodat(int dirfd, const char *pathname, unsigned int mode, int flags) {
    int follow = (flags & AT_SYMLINK_NOFOLLOW) == 0;
    if (!is_write_allowed(dirfd, pathname, follow, 0)) return set_errno_and_fail(EROFS);
    if (flags != 0) {
        long r = raw_syscall6(NR_fchmodat2, dirfd, (long)pathname, mode, flags, 0, 0);
        if (r == -ENOSYS) {
            return set_errno_and_fail(EOPNOTSUPP);
        }
        return finish_syscall(r);
    }
    return finish_syscall(raw_syscall6(NR_fchmodat, dirfd, (long)pathname, mode, 0, 0, 0));
}

int chmod(const char *pathname, unsigned int mode) {
    return fchmodat(AT_FDCWD, pathname, mode, 0);
}

int fchownat(int dirfd, const char *pathname, unsigned int owner, unsigned int group, int flags) {
    int follow = (flags & AT_SYMLINK_NOFOLLOW) == 0;
    if (!is_write_allowed(dirfd, pathname, follow, 0)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_fchownat, dirfd, (long)pathname, owner, group, flags, 0));
}

int chown(const char *pathname, unsigned int owner, unsigned int group) {
    return fchownat(AT_FDCWD, pathname, owner, group, 0);
}

int lchown(const char *pathname, unsigned int owner, unsigned int group) {
    return fchownat(AT_FDCWD, pathname, owner, group, AT_SYMLINK_NOFOLLOW);
}

int mknodat(int dirfd, const char *pathname, unsigned int mode, unsigned long dev) {
    if (!is_write_allowed(dirfd, pathname, 0, 0)) return set_errno_and_fail(EROFS);
    return finish_syscall(raw_syscall6(NR_mknodat, dirfd, (long)pathname, mode, (long)dev, 0, 0));
}

int mknod(const char *pathname, unsigned int mode, unsigned long dev) {
    return mknodat(AT_FDCWD, pathname, mode, dev);
}
