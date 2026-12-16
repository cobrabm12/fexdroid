// Android socket test of XTEST setup. No X server or display needed.
#include "../../app/src/main/cpp/x11_input.c"
#include <assert.h>

enum scenario { STALL, SHORT_SCREEN, MISSING_XTEST, READY };
static int listener;

static void *respond(void *arg) {
    enum scenario test = *(enum scenario *)arg;
    int fd = accept(listener, NULL, NULL);
    assert(fd >= 0);
    uint8_t bytes[36];
    int64_t deadline = now_ms() + SETUP_TIMEOUT_MS + 1000;
    assert(read_full(fd, bytes, 12, deadline) == 0 && bytes[0] == 'l');
    uint8_t reply[44] = { [0] = 1, [6] = 9, [28] = 1, [40] = 42 };
    assert(write_full(fd, reply, 5) == 0);
    if (test == STALL) {
        // The client must time out, close and unblock us even with a partial header.
        assert(read_full(fd, bytes, 1, deadline) == -1);
        close(fd);
        return NULL;
    }
    if (test == SHORT_SCREEN) reply[24] = 8; // vendor padding leaves no room for a screen
    assert(write_full(fd, reply + 5, sizeof reply - 5) == 0);
    if (test != SHORT_SCREEN) {
        assert(read_full(fd, bytes, 16, deadline) == 0 && !memcmp(bytes + 8, "XTEST", 5));
        uint8_t extension[32] = { [0] = 1, [8] = test == READY, [9] = 101 };
        assert(write_full(fd, extension, sizeof extension) == 0);
        if (test == READY) {
            assert(read_full(fd, bytes, sizeof bytes, deadline) == 0);
            assert(bytes[0] == 101 && bytes[4] == X_KeyPress && bytes[5] == 38);
        }
    }
    close(fd);
    return NULL;
}

int main(void) {
    const int display = getpid() + 10000;
    listener = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    int n = snprintf(addr.sun_path + 1, sizeof addr.sun_path - 1, "/tmp/.X11-unix/X%d", display);
    assert(bind(listener, (struct sockaddr *)&addr, offsetof(struct sockaddr_un, sun_path) + 1 + n) == 0);
    assert(listen(listener, 1) == 0);
    for (enum scenario test = STALL; test <= READY; test++) {
        pthread_t server;
        assert(pthread_create(&server, NULL, respond, &test) == 0);
        char message[256];
        int64_t start = now_ms();
        int result = x_connect(display, message, sizeof message);
        int64_t elapsed = now_ms() - start;
        printf("case %d: %s (%lld ms)\n", test, message, (long long)elapsed);
        assert((result == 0) == (test == READY));
        assert(Java_ro_cobrabm_fexdroid_XInput_connected(NULL, NULL) == (test == READY));
        if (test == STALL) assert(elapsed >= SETUP_TIMEOUT_MS - 1 && elapsed < SETUP_TIMEOUT_MS + 1000);
        if (test == READY) {
            assert(x.root == 42);
            fake_input(X_KeyPress, 38, 0, 0);
            close(x.fd);
        }
        pthread_join(server, NULL);
    }
    close(listener);
    puts("PASS: timeout, truncated screen, unavailable XTEST and successful recovery");
}
