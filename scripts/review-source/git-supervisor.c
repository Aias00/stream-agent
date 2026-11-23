/* Linux-only owned Git supervisor. No PID supplied by a caller is ever signalled.
 * The unreaped session leader reserves its PID/PGID until group cleanup is over.
 * PR_SET_CHILD_SUBREAPER keeps double-forked/setsid descendants in our wait tree.
 * stdout is Git output; stderr is a private, bounded lifecycle receipt channel.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#ifdef __linux__
#include <grp.h>
#include <linux/capability.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#endif

#ifdef __linux__
static int cache_fd = -1;
static int active_fd = -1;
static struct stat active_stat;
static char active_text[128];
static int active_length;
static const char *identity_rejected = "REVIEW_SOURCE_IDENTITY_REJECTED_V1\n";

/* Follow each directory component by descriptor. The cache owner is obtained
 * from this inode, never from an argument, the environment or a user database. */
static int open_cache(const char *path) {
    if (*path++ != '/') return -1;
    int dir = open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    for (;;) {
        size_t length = strcspn(path, "/");
        char name[256];
        if (length == 0 || length >= sizeof(name) ||
            (length == 1 && path[0] == '.') ||
            (length == 2 && path[0] == '.' && path[1] == '.')) break;
        memcpy(name, path, length);
        name[length] = '\0';
        int next = openat(dir, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        close(dir);
        if (next < 0 || path[length] == '\0') return next;
        dir = next;
        path += length + 1;
    }
    close(dir);
    return -1;
}

static int owned_directory(int fd, const struct stat *owner) {
    struct stat st;
    return fstat(fd, &st) || (st.st_mode & 0022) ||
        st.st_uid != owner->st_uid || st.st_gid != owner->st_gid;
}

static int owned_layout(const char *path, struct stat *owner) {
    uid_t uid, effective, saved;
    gid_t gid, effective_group, saved_group;
    if (getresuid(&uid, &effective, &saved) || getresgid(&gid, &effective_group, &saved_group) ||
        uid != effective || uid != saved || gid != effective_group || gid != saved_group) return -1;
    cache_fd = open_cache(path);
    if (cache_fd < 0 || fstat(cache_fd, owner) || (owner->st_mode & 0022) ||
        owner->st_uid == 0 || owner->st_gid == 0 ||
        (uid != 0 && (uid != owner->st_uid || gid != owner->st_gid))) return -1;
    int objects = openat(cache_fd, "objects", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (objects < 0) return -1;
    int pack = openat(objects, "pack", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    int bad = pack < 0 || owned_directory(objects, owner) || owned_directory(pack, owner);
    if (pack >= 0) close(pack);
    close(objects);
    return bad ? -1 : 0;
}

static int run_as_owner(const struct stat *owner) {
    if (fchdir(cache_fd) || prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -1;
    if (getuid() == 0 &&
        (prctl(PR_SET_KEEPCAPS, 0, 0, 0, 0) || setgroups(0, NULL) ||
         setresgid(owner->st_gid, owner->st_gid, owner->st_gid) ||
         setresuid(owner->st_uid, owner->st_uid, owner->st_uid) ||
         getgroups(0, NULL) != 0)) return -1;
    struct __user_cap_header_struct header = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct caps[2] = {{0}};
    uid_t uid, effective, saved;
    gid_t gid, effective_group, saved_group;
    if (syscall(SYS_capset, &header, caps) ||
        getresuid(&uid, &effective, &saved) || getresgid(&gid, &effective_group, &saved_group) ||
        uid != owner->st_uid || effective != uid || saved != uid ||
        gid != owner->st_gid || effective_group != gid || saved_group != gid) return -1;
    umask(0077);
    return 0;
}

static int uncertain(void) {
    if (cache_fd >= 0) {
        int f = openat(cache_fd, "stream-agent-maintenance-blocked", O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
        if (f >= 0) {
            const char *text = "REVIEW_SOURCE_CLEANUP_UNCONFIRMED";
            if (write(f, text, strlen(text)) == (ssize_t)strlen(text)) fsync(f);
            close(f);
            fsync(cache_fd);
        }
    }
    /* Never clear the active sentinel or an existing quarantine on a fault. */
    return 125;
}

static int begin(const char *cache, const struct stat *owner) {
    if (!owner) cache_fd = open(cache, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (cache_fd < 0) return -1;
    struct stat st;
    if (!fstatat(cache_fd, "stream-agent-maintenance-blocked", &st, AT_SYMLINK_NOFOLLOW) || errno != ENOENT) return -1;
    int lock = openat(cache_fd, "stream-agent-process.lock",
        O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (lock >= 0) {
        if (owner && getuid() == 0 && fchown(lock, owner->st_uid, owner->st_gid)) return -1;
    } else if (errno == EEXIST) {
        lock = openat(cache_fd, "stream-agent-process.lock", O_RDWR | O_NOFOLLOW | O_CLOEXEC);
    }
    if (lock < 0 || fstat(lock, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1) return -1;
    if (owner && ((st.st_mode & 0077) ||
        ((st.st_uid != owner->st_uid || st.st_gid != owner->st_gid) &&
         !(getuid() == 0 && st.st_uid == 0 && st.st_gid == 0)))) return -1;
    struct flock held = {.l_type = F_WRLCK, .l_whence = SEEK_SET, .l_start = 0, .l_len = 0};
    if (fcntl(lock, F_SETLK, &held)) return -1;
    /* The supervisor owns this second record lock even if its Java parent dies.
     * The sentinel fences a later caller if the supervisor itself is killed. */
    active_fd = openat(cache_fd, "stream-agent-maintenance-running", O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (active_fd < 0 || fstat(active_fd, &active_stat)) return -1;
    active_length = snprintf(active_text, sizeof(active_text), "REVIEW_SOURCE_RUNNING_V1 %ld\n", (long)getpid());
    if (active_length < 1 || active_length >= (int)sizeof(active_text) ||
        write(active_fd, active_text, (size_t)active_length) != active_length ||
        fsync(active_fd) || fstat(active_fd, &active_stat) || fsync(cache_fd)) return -1;
    return 0;
}

static int clear_owned_active(void) {
    struct stat st;
    char text[sizeof(active_text)];
    if (fstatat(cache_fd, "stream-agent-maintenance-running", &st, AT_SYMLINK_NOFOLLOW) ||
        !S_ISREG(st.st_mode) || st.st_dev != active_stat.st_dev || st.st_ino != active_stat.st_ino ||
        st.st_uid != active_stat.st_uid || st.st_gid != active_stat.st_gid ||
        st.st_mode != active_stat.st_mode || st.st_size != active_stat.st_size ||
        st.st_mtim.tv_sec != active_stat.st_mtim.tv_sec || st.st_mtim.tv_nsec != active_stat.st_mtim.tv_nsec ||
        st.st_ctim.tv_sec != active_stat.st_ctim.tv_sec || st.st_ctim.tv_nsec != active_stat.st_ctim.tv_nsec ||
        pread(active_fd, text, sizeof(text), 0) != active_length ||
        memcmp(text, active_text, (size_t)active_length)) return -1;
    if (unlinkat(cache_fd, "stream-agent-maintenance-running", 0) || fsync(cache_fd)) return -1;
    return 0;
}

static long long now_ms(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) _exit(125);
    return (long long)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int pause_ms(int fd, int ms) {
    struct pollfd p = {.fd = fd, .events = POLLIN | POLLHUP};
    int r;
    do { r = poll(fd < 0 ? NULL : &p, fd < 0 ? 0 : 1, ms); } while (r < 0 && errno == EINTR);
    return r;
}

static int copy_output(int fd, size_t *bytes) {
    char block[16384];
    ssize_t count;
    while ((count = read(fd, block, sizeof(block))) != 0) {
        if (count < 0) {
            if (errno == EINTR) continue;
            return errno == EAGAIN ? 0 : -1;
        }
        *bytes += (size_t)count;
        if (*bytes > 8 * 1024 * 1024) return -1;
        ssize_t written = 0;
        while (written < count) {
            ssize_t n = write(STDOUT_FILENO, block + written, (size_t)(count - written));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return -1;
            written += n;
        }
    }
    return 0;
}

/* Only immediate, unreaped children can be signalled by PID: their identities
 * cannot be reused while we are their sole wait owner. Descendants are adopted
 * after their parents die. Bound both work and wall time, and fail closed. */
static int children(pid_t leader, int *escaped) {
    char path[128];
    snprintf(path, sizeof(path), "/proc/self/task/%ld/children", (long)getpid());
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    long id;
    int n = 0, bad = 0;
    while (fscanf(f, "%ld", &id) == 1) {
        if (++n > 4096 || id <= 1 || id == getpid()) { bad = 1; break; }
        if (id == leader) continue;
        pid_t group = getpgid((pid_t)id);
        if (group < 0 && errno != ESRCH) { bad = 1; break; }
        if (group >= 0 && group != leader) *escaped = 1;
        if (kill((pid_t)id, SIGKILL) && errno != ESRCH) { bad = 1; break; }
    }
    if (ferror(f)) bad = 1;
    fclose(f);
    return bad ? -1 : n;
}

int main(int argc, char **argv) {
    if (argc < 5) return 125;
    int owner_mode = !strcmp(argv[3], "--cache-owner");
    int program = owner_mode ? 5 : 4;
    if (argc <= program || strcmp(argv[program - 1], "--")) return 125;
    char *end;
    errno = 0;
    long budget = strtol(argv[1], &end, 10);
    if (errno || *end || budget < 1 || budget > 90000) return 125;
    struct stat owner;
    if (owner_mode && owned_layout(argv[2], &owner)) {
        fputs(identity_rejected, stderr);
        return 126;
    }
    if (begin(argv[2], owner_mode ? &owner : NULL)) return uncertain();
    if (signal(SIGCHLD, SIG_DFL) == SIG_ERR || prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0)) return uncertain();
    int ready[2], output[2];
    if (pipe2(ready, O_CLOEXEC) || pipe2(output, O_CLOEXEC)) return uncertain();
    long long deadline = now_ms() + budget;
    pid_t leader = fork();
    if (leader < 0) return uncertain();
    if (!leader) {
        close(ready[0]);
        close(output[0]);
        if (setsid() != getpid()) _exit(125);
        int null = open("/dev/null", O_RDWR);
        if (null < 0 || dup2(null, STDIN_FILENO) < 0 || dup2(null, STDERR_FILENO) < 0) _exit(125);
        if (null > STDERR_FILENO) close(null);
        if (dup2(output[1], STDOUT_FILENO) < 0) _exit(125);
        close(output[1]);
        /* The leader cannot leave its session; reserve it until cleanup. */
        int identity_failed = owner_mode && run_as_owner(&owner);
        if (write(ready[1], identity_failed ? "I" : "R", 1) != 1) _exit(125);
        close(ready[1]);
        if (identity_failed) _exit(126);
        execv(argv[program], argv + program);
        _exit(127);
    }
    close(ready[1]);
    close(output[1]);
    int output_ready = fcntl(output[0], F_SETFL, O_NONBLOCK) >= 0;
    char r = 0;
    int session = pause_ms(ready[0], 1000) > 0 && read(ready[0], &r, 1) == 1 &&
        (r == 'R' || (owner_mode && r == 'I'));
    close(ready[0]);
    int code = 124, status = 0, fault = !session || !output_ready, escaped = 0;
    size_t bytes = 0;
    while (session && output_ready) {
        if (copy_output(output[0], &bytes)) { code = 125; break; }
        siginfo_t info;
        memset(&info, 0, sizeof(info));
        if (waitid(P_PID, (id_t)leader, &info, WEXITED | WNOHANG | WNOWAIT)) { fault = 1; break; }
        if (info.si_pid == leader) {
            code = info.si_code == CLD_EXITED ? info.si_status : 128 + info.si_status;
            break;
        }
        if (now_ms() >= deadline) break;
        /* EOF (including JVM death), or any command, cancels owned work. */
        if (pause_ms(STDIN_FILENO, 10) != 0) break;
    }
    /* Group number is reserved by the still-unreaped child even on normal exit.
     * Never reap it first and never use a caller-supplied or persisted PGID. */
    if (session && kill(-leader, SIGKILL) && errno != ESRCH) fault = 1;
    if (kill(leader, SIGKILL) && errno != ESRCH) fault = 1;
    long long cleanup_deadline = now_ms() + 3000;
    for (;;) {
        if (children(leader, &escaped) < 0) fault = 1;
        /* Reap adopted children, keeping the leader's PID reserved while its
         * group might still be present. No more group signalling after here. */
        pid_t waited;
        int reaped = 0;
        do {
            waited = waitpid(-1, &status, WNOHANG);
            if (++reaped > 4096 || now_ms() >= cleanup_deadline) return uncertain();
        } while (waited > 0);
        if (waited < 0 && errno == ECHILD) {
            /* Drain again after quiescence: output may have arrived between the
             * last nonblocking read and observing the leader's exit. An orphan
             * holding stdout must not delay cleanup until the work deadline. */
            if (output_ready && copy_output(output[0], &bytes)) code = 125;
            close(output[0]);
            if (fault || escaped || clear_owned_active()) return uncertain();
            if (r == 'I') {
                fputs(identity_rejected, stderr);
                return 126;
            }
            dprintf(STDERR_FILENO, "REVIEW_SOURCE_QUIESCENT_V1 %d\n", code);
            return 0;
        }
        if (waited < 0 && errno != EINTR) return uncertain();
        if (now_ms() >= cleanup_deadline) return uncertain();
        pause_ms(-1, 10);
    }
}
#else
/* Unsupported OS cannot certify adopted descendants. Do not launch Git. */
int main(void) { return 125; }
#endif
