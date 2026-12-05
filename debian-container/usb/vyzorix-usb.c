/*
 * vyzorix-usb — drive a USB device that the phone granted to this container.
 *
 * The device's descriptor never exists in this userspace: the app opened it with
 * `UsbManager.openDevice()` and the bridge passed the *fd* over the unix socket
 * with SCM_RIGHTS. libusb cannot open a path we cannot see, so the fd is wrapped
 * with `libusb_wrap_sys_device()`, which adopts an existing descriptor instead of
 * scanning /dev/bus/usb.
 *
 * Usage (inside the container):
 *   VYZORIX_BRIDGE_TOKEN=... vyzorix-usb --socket /run/vyzorix/android.sock list
 *   VYZORIX_BRIDGE_TOKEN=... vyzorix-usb --socket ... attach 1-1
 *   VYZORIX_BRIDGE_TOKEN=... vyzorix-usb --socket ... events [since]
 *
 * Exit codes: 0 ok, 1 usage, 2 bridge error, 3 libusb error.
 *
 * This file is deliberately self-contained: it speaks the bridge framing directly
 * rather than linking the CLI's client, so it can be dropped into a rootfs that
 * has libusb but not the rest of the tooling.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <libusb-1.0/libusb.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define FRAME_REQUEST 0x01
#define FRAME_RESPONSE 0x02
#define MAX_PAYLOAD (1 << 20)

/* ------------------------------------------------------------------ framing */

static int write_all(int fd, const void *buf, size_t len) {
    const char *p = (const char *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static int send_frame(int fd, uint8_t type, const char *json) {
    size_t len = strlen(json);
    if (len > MAX_PAYLOAD) return -1;

    uint8_t header[5];
    header[0] = (uint8_t)((len >> 24) & 0xFF);
    header[1] = (uint8_t)((len >> 16) & 0xFF);
    header[2] = (uint8_t)((len >> 8) & 0xFF);
    header[3] = (uint8_t)(len & 0xFF);
    header[4] = type;

    if (write_all(fd, header, sizeof(header)) != 0) return -1;
    return write_all(fd, json, len);
}

/*
 * Reads one frame with recvmsg, so a descriptor that rides the frame is not lost.
 * A plain read() would consume the byte that carries the ancillary data and the
 * fd would be dropped by the kernel.
 */
static int recv_frame(int fd, uint8_t *out_type, char **out_json, int *out_fd) {
    uint8_t buf[65536];
    struct iovec iov = {.iov_base = buf, .iov_len = sizeof(buf)};

    char control[CMSG_SPACE(sizeof(int) * 4)];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);

    ssize_t n;
    do {
        n = recvmsg(fd, &msg, 0);
    } while (n < 0 && errno == EINTR);
    if (n <= 0) return -1;

    *out_fd = -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c != NULL; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            memcpy(out_fd, CMSG_DATA(c), sizeof(int));
        }
    }

    if (n < 5) return -1;
    size_t len = ((size_t)buf[0] << 24) | ((size_t)buf[1] << 16) | ((size_t)buf[2] << 8) | buf[3];
    *out_type = buf[4];
    if (len > MAX_PAYLOAD || (size_t)n < 5 + len) return -1;

    char *json = malloc(len + 1);
    if (json == NULL) return -1;
    memcpy(json, buf + 5, len);
    json[len] = '\0';
    *out_json = json;
    return 0;
}

/* ------------------------------------------------------------------- bridge */

static int connect_bridge(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        perror("socket");
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        perror("connect");
        close(fd);
        return -1;
    }
    return fd;
}

/* Escapes the characters JSON strings care about. The token is base64url in
 * practice, but a quote here would forge a request, so it is not assumed. */
static void json_escape(const char *in, char *out, size_t out_size) {
    size_t j = 0;
    for (size_t i = 0; in[i] != '\0' && j + 7 < out_size; i++) {
        unsigned char c = (unsigned char)in[i];
        if (c == '"' || c == '\\') {
            out[j++] = '\\';
            out[j++] = (char)c;
        } else if (c < 0x20) {
            j += (size_t)snprintf(out + j, out_size - j, "\\u%04x", c);
        } else {
            out[j++] = (char)c;
        }
    }
    out[j] = '\0';
}

static int authenticate(int fd, const char *token) {
    char escaped[512];
    json_escape(token, escaped, sizeof(escaped));

    char request[1024];
    snprintf(request, sizeof(request),
             "{\"id\":\"auth\",\"api\":\"auth\",\"args\":{\"token\":\"%s\"}}", escaped);
    if (send_frame(fd, FRAME_REQUEST, request) != 0) return -1;

    uint8_t type = 0;
    char *json = NULL;
    int extra = -1;
    if (recv_frame(fd, &type, &json, &extra) != 0) return -1;
    if (extra >= 0) close(extra);

    int ok = (type == FRAME_RESPONSE) && strstr(json, "\"ok\":true") != NULL;
    free(json);
    return ok ? 0 : -1;
}

/* Sends one API call and returns the response JSON. `fd_out` receives a
 * descriptor when the response carried one. */
static char *call(int fd, const char *id, const char *api, const char *args_json, int *fd_out) {
    char request[2048];
    snprintf(request, sizeof(request), "{\"id\":\"%s\",\"api\":\"%s\",\"args\":%s}", id, api,
             args_json);

    if (send_frame(fd, FRAME_REQUEST, request) != 0) return NULL;

    uint8_t type = 0;
    char *json = NULL;
    int got_fd = -1;
    if (recv_frame(fd, &type, &json, &got_fd) != 0) return NULL;

    *fd_out = got_fd;
    return json;
}

/* -------------------------------------------------------------------- libusb */

static int describe(int fd) {
    libusb_context *ctx = NULL;
    libusb_device_handle *handle = NULL;
    libusb_device *device = NULL;
    struct libusb_device_descriptor descriptor;

    if (libusb_init(&ctx) != 0) {
        fprintf(stderr, "libusb_init failed\n");
        return 3;
    }

    int rc = libusb_wrap_sys_device(ctx, (intptr_t)fd, &handle);
    if (rc != 0) {
        fprintf(stderr, "libusb_wrap_sys_device: %s\n", libusb_error_name(rc));
        libusb_exit(ctx);
        return 3;
    }

    device = libusb_get_device(handle);
    if (device == NULL || libusb_get_device_descriptor(device, &descriptor) != 0) {
        fprintf(stderr, "could not read the device descriptor\n");
        libusb_close(handle);
        libusb_exit(ctx);
        return 3;
    }

    printf("vendor=0x%04x product=0x%04x class=%u interfaces=%u\n", descriptor.idVendor,
           descriptor.idProduct, descriptor.bDeviceClass, descriptor.bNumConfigurations);

    /* A CDC device is claimed by cdc_acm in the *host* kernel only if the host
     * bound it; on Android the app holds the fd, so claiming here works. Report
     * what the descriptor says rather than assuming. */
    if (descriptor.bDeviceClass == 2) {
        printf("note: device declares CDC (class 2); on a host with cdc_acm bound this "
               "interface would need detaching first\n");
    }

    libusb_close(handle);
    libusb_exit(ctx);
    return 0;
}

/* ---------------------------------------------------------------------- main */

static void usage(void) {
    fprintf(stderr,
            "usage: vyzorix-usb --socket PATH <list|attach NAME|events [SINCE]>\n"
            "  VYZORIX_BRIDGE_TOKEN must be set (the session token the container was given)\n");
}

int main(int argc, char **argv) {
    const char *socket_path = NULL;
    const char *command = NULL;
    const char *argument = NULL;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) {
            socket_path = argv[++i];
        } else if (command == NULL) {
            command = argv[i];
        } else {
            argument = argv[i];
        }
    }

    if (socket_path == NULL || command == NULL) {
        usage();
        return 1;
    }

    const char *token = getenv("VYZORIX_BRIDGE_TOKEN");
    if (token == NULL || *token == '\0') {
        fprintf(stderr, "VYZORIX_BRIDGE_TOKEN is not set\n");
        return 1;
    }

    int fd = connect_bridge(socket_path);
    if (fd < 0) return 2;

    if (authenticate(fd, token) != 0) {
        fprintf(stderr, "bridge authentication failed\n");
        close(fd);
        return 2;
    }

    int status = 0;
    int passed_fd = -1;

    if (strcmp(command, "list") == 0) {
        char *json = call(fd, "usb-state", "usb_state", "{}", &passed_fd);
        if (json == NULL) {
            status = 2;
        } else {
            printf("%s\n", json);
            free(json);
        }
    } else if (strcmp(command, "events") == 0) {
        char args[64];
        snprintf(args, sizeof(args), "{\"since\":\"%s\"}", argument != NULL ? argument : "0");
        char *json = call(fd, "usb-events", "usb_events", args, &passed_fd);
        if (json == NULL) {
            status = 2;
        } else {
            printf("%s\n", json);
            free(json);
        }
    } else if (strcmp(command, "attach") == 0) {
        if (argument == NULL) {
            usage();
            close(fd);
            return 1;
        }
        char escaped[256];
        json_escape(argument, escaped, sizeof(escaped));

        char args[512];
        /* passFd is the whole point: the response's frame carries the descriptor. */
        snprintf(args, sizeof(args), "{\"name\":\"%s\",\"passFd\":\"true\"}", escaped);

        char *json = call(fd, "usb-attach", "usb_attach", args, &passed_fd);
        if (json == NULL) {
            status = 2;
        } else {
            printf("%s\n", json);
            free(json);

            if (passed_fd < 0) {
                fprintf(stderr, "the response carried no descriptor\n");
                status = 2;
            } else {
                status = describe(passed_fd);
                close(passed_fd);
            }
        }
    } else {
        usage();
        status = 1;
    }

    if (passed_fd >= 0 && status != 0) close(passed_fd);
    close(fd);
    return status;
}
