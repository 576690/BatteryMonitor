// Detached ARM64 sampler. The nine-column log is also read by older app versions.
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

namespace {
constexpr int version = 5;
constexpr int flags = O_CLOEXEC | O_NOFOLLOW;

struct Node {
    const char *name;
    int fd = -1;
    char value[64]{};

    const char *readValue(bool tryBms = false) {
        if (fd < 0) {
            char path[128];
            snprintf(path, sizeof path, "/sys/class/power_supply/battery/%s", name);
            fd = open(path, O_RDONLY | flags);
            if (fd < 0 && tryBms) {
                snprintf(path, sizeof path, "/sys/class/power_supply/bms/%s", name);
                fd = open(path, O_RDONLY | flags);
            }
        }
        ssize_t n = fd < 0 ? -1 : pread(fd, value, sizeof value - 1, 0);
        if (n <= 0) {
            if (fd >= 0) close(fd);
            fd = -1;
            return value[0] = 0, value;
        }
        value[n] = 0;
        value[strcspn(value, "\r\n")] = 0;
        return value;
    }
};

int batteryStatus(const char *s) {
    if (!strcmp(s, "Charging")) return 2;
    if (!strcmp(s, "Discharging")) return 3;
    if (!strcmp(s, "Not charging")) return 4;
    if (!strcmp(s, "Full")) return 5;
    return 0;
}

// Only fixed system commands. Stop reading as soon as the relevant field arrives.
void queryScreen(bool &awake) {
    FILE *pipe = popen("exec /system/bin/dumpsys -t 1 power", "r");
    if (!pipe) return;
    char line[1024];
    while (fgets(line, sizeof line, pipe)) {
        if (const char *p = strstr(line, "mWakefulness=")) {
            awake = !strncmp(p + strlen("mWakefulness="), "Awake", 5);
            break;
        }
    }
    pclose(pipe);
}

bool parsePackage(const char *line, char (&pkg)[256]) {
    const char *record = strstr(line, "ResumedActivity=ActivityRecord{");
    if (!record) return false;
    const char *user = strstr(record, " u");
    if (!user) return false;
    const char *start = strchr(user + 2, ' ');
    if (!start) return false;
    ++start;
    size_t n = strspn(start, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._");
    if (!n || n >= sizeof pkg || start[n] != '/') return false;
    memcpy(pkg, start, n);
    pkg[n] = 0;
    return true;
}

void queryPackage(char (&pkg)[256]) {
    pkg[0] = 0;
    FILE *pipe = popen("exec /system/bin/dumpsys -t 1 activity activities", "r");
    if (!pipe) return;
    char line[2048];
    while (fgets(line, sizeof line, pipe) && !parsePackage(line, pkg)) {}
    pclose(pipe);
}

int openLog(const char *path) {
    int fd = open(path, O_CREAT | O_APPEND | O_WRONLY | flags, 0644);
    if (fd >= 0) fchmod(fd, 0644);
    return fd;
}

// Preserve a complete tail across rotation so a returning UI can ingest the latest samples.
void rotate(int &fd, const char *path) {
    struct stat st{};
    if (fstat(fd, &st) || st.st_size <= 4 * 1024 * 1024) return;
    constexpr size_t size = 512 * 1024;
    char *buf = static_cast<char *>(malloc(size));
    if (!buf) return;
    int src = open(path, O_RDONLY | flags);
    if (src >= 0 && pread(src, buf, size, st.st_size - size) == ssize_t(size)) {
        char *first = static_cast<char *>(memchr(buf, '\n', size));
        char tmp[1024];
        snprintf(tmp, sizeof tmp, "%s.tmp", path);
        int out = open(tmp, O_CREAT | O_TRUNC | O_WRONLY | O_APPEND | flags, 0644);
        if (out >= 0) {
            ssize_t bytes = first ? buf + size - first - 1 : 0;
            if (bytes && write(out, first + 1, bytes) == bytes && !rename(tmp, path)) {
                close(fd);
                fd = out;
            } else {
                close(out);
                unlink(tmp);
            }
        }
    }
    if (src >= 0) close(src);
    free(buf);
}
} // namespace

int main(int argc, char **argv) {
    if (argc != 5 || strcmp(argv[1], "--run")) return 2;
    umask(022);
    const char *log = argv[2], *pid = argv[3], *state = argv[4];
    int lock = open(pid, O_CREAT | O_WRONLY | flags, 0644);
    if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB)) return 3;
    int fd = openLog(log);
    if (fd < 0 || ftruncate(lock, 0) || dprintf(lock, "%d\n", getpid()) < 0) return 4;
    char tmp[1024];
    snprintf(tmp, sizeof tmp, "%s.tmp", state);
    Node current{"current_now"}, volts{"voltage_now"}, level{"capacity"}, temp{"temp"};
    Node status{"status"}, counter{"charge_counter"}, full{"charge_full"};
    bool awake = false;
    char pkg[256]{};
    time_t nextCheck = 0, nextBeat = 0, nextFull = 0;
    int previous = -1;
    while (!access(pid, F_OK) && !access(log, F_OK)) {
        timespec deadline{};
        clock_gettime(CLOCK_MONOTONIC, &deadline);
        const time_t tick = deadline.tv_sec, now = time(nullptr);
        const int mode = batteryStatus(status.readValue());
        const int interval = (mode == 3 || mode == 4) ? 3 : 15;
        if (tick >= nextCheck || mode != previous) {
            queryScreen(awake);
            if (awake) queryPackage(pkg);
            else pkg[0] = 0;
            nextCheck = tick + 6;
        }
        if (dprintf(fd, "%ld|%d|%s|%s|%s|%s|%d|%s|%s\n", long(now), int(awake),
                    level.readValue(), volts.readValue(), current.readValue(), temp.readValue(),
                    mode, counter.readValue(true), pkg) < 0) return 5;
        if (tick >= nextBeat || mode != previous) {
            if (tick >= nextFull) {
                full.readValue(true);
                nextFull = tick + (full.value[0] ? 600 : 30);
            }
            int out = open(tmp, O_CREAT | O_TRUNC | O_WRONLY | flags, 0644);
            if (out < 0) return 6;
            int n = dprintf(out, "%d|%ld|%d|%d|%s|%d\n", getpid(), long(now),
                            int(awake), interval, full.value, version);
            close(out);
            if (n < 0 || rename(tmp, state)) return 7;
            nextBeat = tick + 15;
            rotate(fd, log);
        }
        previous = mode;
        // No wake alarm or wakelock. Suspend pauses the monotonic clock.
        deadline.tv_sec += interval;
        while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &deadline, nullptr) == EINTR) {}
    }
    return 0;
}
