// Exercise the real framebuffer handshake with a local stand-in for fxshmd.
#include "../../app/src/main/cpp/display_bridge.c"
#include <assert.h>
#include <dirent.h>
#include <fcntl.h>

enum scenario { STALL, SHORT_REPLY, EXTRA_FD, REFUSED, READY };
static int listener;

static void *respond(void *arg) {
    enum scenario test = *(enum scenario *)arg;
    int peer = accept(listener, NULL, NULL);
    assert(peer >= 0);
    struct fxshm_req req;
    assert(recv(peer, &req, sizeof req, 0) == sizeof req && req.op == FXSHM_OP_ATTACH);
    if (test == STALL) {
        struct pollfd p = { peer, POLLIN, 0 };
        poll(&p, 1, 2000);
    } else {
        struct fxshm_resp resp = { .seg.segsz = 4096 };
        if (test == REFUSED) { resp.result = -1; resp.err = EACCES; }
        struct iovec io = { &resp, sizeof resp - (test == SHORT_REPLY) };
        int fd = open("/dev/null", O_RDONLY);
        assert(fd >= 0);
        int rights[] = { fd, fd };
        size_t bytes = test == EXTRA_FD ? sizeof rights : sizeof fd;
        char buf[CMSG_SPACE(sizeof rights)] = {0};
        struct msghdr msg = { .msg_iov = &io, .msg_iovlen = 1, .msg_control = buf, .msg_controllen = CMSG_SPACE(bytes) };
        struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(bytes);
        memcpy(CMSG_DATA(c), rights, bytes);
        assert(sendmsg(peer, &msg, MSG_NOSIGNAL) == (ssize_t)io.iov_len);
        close(fd);
    }
    close(peer);
    return NULL;
}

static int fd_count(void) {
    DIR *dir = opendir("/proc/self/fd");
    assert(dir);
    int count = 0;
    while (readdir(dir)) count++;
    closedir(dir);
    return count;
}

int main(void) {
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    // Empty path selects a full-length abstract address, also used by fxshm_attach below.
    listener = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    assert(bind(listener, (struct sockaddr *)&addr, sizeof addr) == 0);
    assert(listen(listener, 1) == 0);
    int failures = 0;
    for (enum scenario test = STALL; test <= READY; test++) {
        int before = fd_count();
        pthread_t server;
        assert(pthread_create(&server, NULL, respond, &test) == 0);
        int sock = -1;
        size_t size = 0;
        long long start = now_ns();
        int fd = fxshm_attach(addr.sun_path, 42, &sock, &size);
        int err = errno;
        long long ms = (now_ns() - start) / 1000000;
        if (fd >= 0) { close(fd); close(sock); }
        pthread_join(server, NULL);
        int leaks = fd_count() - before;
        printf("case %d: %lld ms, attached=%d, fd delta=%d\n", test, ms, fd >= 0, leaks);
        if (leaks || (fd >= 0) != (test == READY) ||
            (test == READY && size != 4096) || (test == REFUSED && err != EACCES) ||
            (test == STALL && (err != ETIMEDOUT || ms > 1500))) failures++;
    }
    close(listener);
    return failures != 0;
}
