/*
 * landlock_wrap.c — Lightweight host-side Android arm64 wrapper for PRoot.
 *
 * Applies Linux Landlock LSM filesystem (ABI >= 1) and TCP network (ABI >= 4) rules
 * to lock down the entire PRoot + Debian process tree before execv'ing libproot.so.
 * Gracefully falls back (no-op) only on older kernels where Landlock is unsupported (ABI < 1);
 * when Landlock IS supported and CA_LL_STRICT=1 is set, fails closed on any enforcement error.
 *
 * Env inputs (all stripped before exec):
 *   CA_LL_STRICT=1                  Enable Landlock restriction (fail-closed if supported)
 *   CA_LL_RO_PATHS=p1:p2:...        Host paths allowed read + execute
 *   CA_LL_RW_PATHS=p1:p2:...        Host paths allowed read + write + execute (file-only mask on non-dirs)
 *   CA_LL_NET_MODE=offline|proxy|allow  Optional ABI >= 4 TCP connect restriction mode
 *   CA_LL_ALLOWED_TCP_PORTS=p1,p2   Allowed outbound TCP ports in proxy mode (e.g. local proxy port)
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef __NR_landlock_create_ruleset
#define __NR_landlock_create_ruleset 444
#endif
#ifndef __NR_landlock_add_rule
#define __NR_landlock_add_rule 445
#endif
#ifndef __NR_landlock_restrict_self
#define __NR_landlock_restrict_self 446
#endif

#ifndef PR_SET_NO_NEW_PRIVS
#define PR_SET_NO_NEW_PRIVS 38
#endif

#define LANDLOCK_CREATE_RULESET_VERSION (1U << 0)
#define LANDLOCK_RULE_PATH_BENEATH      1
#define LANDLOCK_RULE_NET_PORT          2

#define LL_FS_EXECUTE      (1ULL << 0)
#define LL_FS_WRITE_FILE   (1ULL << 1)
#define LL_FS_READ_FILE    (1ULL << 2)
#define LL_FS_READ_DIR     (1ULL << 3)
#define LL_FS_REMOVE_DIR   (1ULL << 4)
#define LL_FS_REMOVE_FILE  (1ULL << 5)
#define LL_FS_MAKE_CHAR    (1ULL << 6)
#define LL_FS_MAKE_DIR     (1ULL << 7)
#define LL_FS_MAKE_REG     (1ULL << 8)
#define LL_FS_MAKE_SOCK    (1ULL << 9)
#define LL_FS_MAKE_FIFO    (1ULL << 10)
#define LL_FS_MAKE_BLOCK   (1ULL << 11)
#define LL_FS_MAKE_SYM     (1ULL << 12)
#define LL_FS_REFER        (1ULL << 13)
#define LL_FS_TRUNCATE     (1ULL << 14)

#define LL_NET_BIND_TCP    (1ULL << 0)
#define LL_NET_CONNECT_TCP (1ULL << 1)

struct ll_ruleset_attr {
    uint64_t handled_access_fs;
    uint64_t handled_access_net;
};

struct ll_path_beneath_attr {
    uint64_t allowed_access;
    int32_t parent_fd;
} __attribute__((packed));

struct ll_net_port_attr {
    uint64_t allowed_access;
    uint64_t port;
};

static uint64_t file_only_mask(uint64_t access) {
    return access & (LL_FS_EXECUTE | LL_FS_WRITE_FILE | LL_FS_READ_FILE | LL_FS_TRUNCATE);
}

static int add_path_list(int ruleset_fd, const char *colon_list, uint64_t dir_access) {
    if (!colon_list || !*colon_list) return 0;
    char *copy = strdup(colon_list);
    if (!copy) {
        fprintf(stderr, "landlock_wrap: OOM duplicating path list\n");
        return -1;
    }

    int rc = 0;
    char *saveptr = NULL;
    for (char *tok = strtok_r(copy, ":", &saveptr); tok != NULL; tok = strtok_r(NULL, ":", &saveptr)) {
        if (!*tok) continue;
        int fd = open(tok, O_PATH | O_CLOEXEC);
        if (fd < 0) {
            if (errno == ENOENT || errno == ENOTDIR) {
                continue; /* Optional path absent on this device */
            }
            fprintf(stderr, "landlock_wrap: open(%s) failed: %s\n", tok, strerror(errno));
            continue;
        }

        struct stat st;
        uint64_t allowed;
        if (fstat(fd, &st) != 0) {
            /* Fail closed to file-only mask rather than granting directory rights */
            allowed = file_only_mask(dir_access);
        } else if (!S_ISDIR(st.st_mode)) {
            allowed = file_only_mask(dir_access);
        } else {
            allowed = dir_access;
        }

        if (allowed != 0) {
            struct ll_path_beneath_attr attr;
            attr.allowed_access = allowed;
            attr.parent_fd = fd;
            if (syscall(__NR_landlock_add_rule, ruleset_fd, LANDLOCK_RULE_PATH_BENEATH, &attr, 0) != 0) {
                fprintf(stderr, "landlock_wrap: landlock_add_rule(%s) failed: %s\n", tok, strerror(errno));
                close(fd);
                rc = -1;
                break;
            }
        }
        close(fd);
    }
    free(copy);
    return rc;
}

static int add_tcp_port_list(int ruleset_fd, const char *port_list) {
    if (!port_list || !*port_list) return 0;
    char *copy = strdup(port_list);
    if (!copy) {
        fprintf(stderr, "landlock_wrap: OOM duplicating port list\n");
        return -1;
    }

    int rc = 0;
    char *saveptr = NULL;
    for (char *tok = strtok_r(copy, ",:", &saveptr); tok != NULL; tok = strtok_r(NULL, ",:", &saveptr)) {
        if (!*tok) continue;
        char *endptr = NULL;
        errno = 0;
        unsigned long port = strtoul(tok, &endptr, 10);
        if (errno != 0 || endptr == tok || *endptr != '\0' || port == 0 || port > 65535UL) {
            fprintf(stderr, "landlock_wrap: invalid TCP port '%s'\n", tok);
            rc = -1;
            break;
        }
        struct ll_net_port_attr attr;
        attr.allowed_access = LL_NET_CONNECT_TCP;
        attr.port = (uint64_t)port;
        if (syscall(__NR_landlock_add_rule, ruleset_fd, LANDLOCK_RULE_NET_PORT, &attr, 0) != 0) {
            fprintf(stderr, "landlock_wrap: landlock_add_rule(port=%lu) failed: %s\n", port, strerror(errno));
            rc = -1;
            break;
        }
    }
    free(copy);
    return rc;
}

/* Returns 0 on success (or graceful no-op on kernels without Landlock), -1 on fail-closed error. */
static int apply_landlock_if_supported(
    const char *ro_paths,
    const char *rw_paths,
    const char *net_mode,
    const char *allowed_tcp_ports
) {
    long abi = syscall(__NR_landlock_create_ruleset, NULL, 0, LANDLOCK_CREATE_RULESET_VERSION);
    if (abi < 1) {
        return 0; /* Kernel does not support Landlock; rely on PRoot + LD_PRELOAD */
    }

    uint64_t handled_fs = LL_FS_EXECUTE | LL_FS_WRITE_FILE | LL_FS_READ_FILE | LL_FS_READ_DIR |
                          LL_FS_REMOVE_DIR | LL_FS_REMOVE_FILE | LL_FS_MAKE_CHAR | LL_FS_MAKE_DIR |
                          LL_FS_MAKE_REG | LL_FS_MAKE_SOCK | LL_FS_MAKE_FIFO | LL_FS_MAKE_BLOCK |
                          LL_FS_MAKE_SYM;
    if (abi >= 2) handled_fs |= LL_FS_REFER;
    if (abi >= 3) handled_fs |= LL_FS_TRUNCATE;

    uint64_t handled_net = 0;
    int allow_ports = 0;
    if (abi >= 4 && net_mode != NULL) {
        if (strcmp(net_mode, "offline") == 0) {
            handled_net = LL_NET_CONNECT_TCP;
        } else if (strcmp(net_mode, "proxy") == 0) {
            handled_net = LL_NET_CONNECT_TCP;
            allow_ports = 1;
        }
    }

    struct ll_ruleset_attr attr;
    attr.handled_access_fs = handled_fs;
    attr.handled_access_net = handled_net;
    size_t attr_size = (abi >= 4 && handled_net != 0)
        ? sizeof(struct ll_ruleset_attr)
        : sizeof(uint64_t);

    int ruleset_fd = (int)syscall(__NR_landlock_create_ruleset, &attr, attr_size, 0);
    if (ruleset_fd < 0) {
        fprintf(stderr, "landlock_wrap: landlock_create_ruleset(abi=%ld) failed: %s\n", abi, strerror(errno));
        return -1;
    }

    uint64_t ro_access = LL_FS_EXECUTE | LL_FS_READ_FILE | LL_FS_READ_DIR;
    uint64_t rw_access = handled_fs;

    if (add_path_list(ruleset_fd, ro_paths, ro_access) != 0 ||
        add_path_list(ruleset_fd, rw_paths, rw_access) != 0) {
        close(ruleset_fd);
        return -1;
    }
    if (allow_ports && add_tcp_port_list(ruleset_fd, allowed_tcp_ports) != 0) {
        close(ruleset_fd);
        return -1;
    }

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        fprintf(stderr, "landlock_wrap: prctl(PR_SET_NO_NEW_PRIVS) failed: %s\n", strerror(errno));
        close(ruleset_fd);
        return -1;
    }
    if (syscall(__NR_landlock_restrict_self, ruleset_fd, 0) != 0) {
        fprintf(stderr, "landlock_wrap: landlock_restrict_self failed: %s\n", strerror(errno));
        close(ruleset_fd);
        return -1;
    }
    close(ruleset_fd);
    return 0;
}

static char *dup_env_or_fail(const char *name, int *oom_flag) {
    const char *v = getenv(name);
    if (!v || !*v) return NULL;
    char *copy = strdup(v);
    if (!copy) *oom_flag = 1;
    return copy;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "Usage: landlock_wrap <target_exec> [args...]\n");
        return 126;
    }

    /* Put the entire PRoot tree into its own session/process group for clean teardown. */
    setsid();

    const char *strict = getenv("CA_LL_STRICT");
    int is_strict = (strict && strcmp(strict, "1") == 0);
    int oom = 0;
    char *ro_copy = NULL;
    char *rw_copy = NULL;
    char *net_mode_copy = NULL;
    char *ports_copy = NULL;

    if (is_strict) {
        ro_copy = dup_env_or_fail("CA_LL_RO_PATHS", &oom);
        rw_copy = dup_env_or_fail("CA_LL_RW_PATHS", &oom);
        net_mode_copy = dup_env_or_fail("CA_LL_NET_MODE", &oom);
        ports_copy = dup_env_or_fail("CA_LL_ALLOWED_TCP_PORTS", &oom);
    }

    unsetenv("CA_LL_STRICT");
    unsetenv("CA_LL_RO_PATHS");
    unsetenv("CA_LL_RW_PATHS");
    unsetenv("CA_LL_NET_MODE");
    unsetenv("CA_LL_ALLOWED_TCP_PORTS");

    int rc = 0;
    if (is_strict) {
        if (oom) {
            fprintf(stderr, "landlock_wrap: OOM reading sandbox configuration\n");
            rc = -1;
        } else {
            rc = apply_landlock_if_supported(ro_copy, rw_copy, net_mode_copy, ports_copy);
        }
    }

    free(ro_copy);
    free(rw_copy);
    free(net_mode_copy);
    free(ports_copy);

    if (rc != 0) {
        return 126;
    }

    execv(argv[1], &argv[1]);
    fprintf(stderr, "landlock_wrap: execv(%s) failed: %s\n", argv[1], strerror(errno));
    return 127;
}
