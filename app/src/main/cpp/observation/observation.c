#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <signal.h>
#include <stdint.h>
#include <unistd.h>

#include "zdtun/zdtun.h"
#include "zdtun/third_party/net_headers.h"

typedef struct {
    JNIEnv *env;
    jobject tunnel;
    jmethodID protect_socket;
    jmethodID report_connection;
    int tun_fd;
    bool failed;
    bool closing;
} observer_t;

typedef struct {
    int64_t first_seen;
    int64_t last_seen;
    uint64_t sent;
    uint64_t received;
} connection_t;

static int64_t now_ms(void) {
    struct timespec now = {0};
    clock_gettime(CLOCK_REALTIME, &now);
    return (int64_t) now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static int protect_socket(zdtun_t *tun, socket_t socket) {
    observer_t *observer = zdtun_userdata(tun);
    int flags = fcntl(socket, F_GETFL);
    if (flags < 0 || fcntl(socket, F_SETFL, flags | O_NONBLOCK) < 0) return -1;
    if (!(*observer->env)->CallBooleanMethod(
            observer->env, observer->tunnel, observer->protect_socket, (jint) socket)) {
        observer->failed = true;
        return -1;
    }
    return 0;
}

static int open_connection(zdtun_t *tun, zdtun_conn_t *conn) {
    connection_t *record = calloc(1, sizeof(*record));
    if (record == NULL) {
        ((observer_t *) zdtun_userdata(tun))->failed = true;
        return -1;
    }
    record->first_seen = record->last_seen = now_ms();
    zdtun_conn_set_userdata(conn, record);
    return 0;
}

static void close_connection(zdtun_t *tun, const zdtun_conn_t *conn) {
    observer_t *observer = zdtun_userdata(tun);
    connection_t *record = zdtun_conn_get_userdata(conn);
    const zdtun_5tuple_t *tuple = zdtun_conn_get_5tuple(conn);
    JNIEnv *env = observer->env;
    char address[INET6_ADDRSTRLEN];

    if (!(*env)->ExceptionCheck(env) && inet_ntop(tuple->ipver == 4 ? AF_INET : AF_INET6,
            &tuple->dst_ip, address, sizeof(address)) != NULL) {
        jstring destination = (*env)->NewStringUTF(env, address);
        if (destination != NULL) {
            (*env)->CallVoidMethod(env, observer->tunnel, observer->report_connection, destination,
                    (jint) ntohs(tuple->dst_port), (jint) tuple->ipproto,
                    (jlong) record->first_seen, (jlong) record->last_seen,
                    (jlong) record->sent, (jlong) record->received);
            (*env)->DeleteLocalRef(env, destination);
        }
    }
    free(record);
}

static int send_to_app(zdtun_t *tun, zdtun_pkt_t *packet, const zdtun_conn_t *conn) {
    observer_t *observer = zdtun_userdata(tun);
    if (observer->closing) return -1;

    ssize_t written;
    do {
        written = write(observer->tun_fd, packet->buf, packet->len);
    } while (written < 0 && errno == EINTR);
    if (written < 0 && errno != EAGAIN && errno != ENOBUFS) observer->failed = true;
    if (written != packet->len) return -1;

    connection_t *record = zdtun_conn_get_userdata(conn);
    record->received += written;
    record->last_seen = now_ms();
    return 0;
}

static void forward_from_app(zdtun_t *tun, const char *buffer, uint16_t length) {
    zdtun_pkt_t packet;
    if (zdtun_parse_pkt(tun, buffer, length, &packet) != 0 ||
            (packet.flags & ZDTUN_PKT_IS_FRAGMENT) != 0) return;

    bool new_flow = packet.tuple.ipproto != IPPROTO_TCP ||
            (packet.tcp->th_flags & (TH_SYN | TH_ACK)) == TH_SYN;
    zdtun_conn_t *conn = zdtun_lookup(tun, &packet.tuple, new_flow);
    if (conn == NULL) return;

    connection_t *record = zdtun_conn_get_userdata(conn);
    record->sent += packet.len;
    record->last_seen = now_ms();
    if (zdtun_forward(tun, &packet, conn) != 0) zdtun_conn_close(tun, conn, CONN_STATUS_ERROR);
}

JNIEXPORT jboolean JNICALL
Java_com_njlabs_showjava_observation_ObservationTunnel_run(
        JNIEnv *env, jobject tunnel, jint tun_fd, jint stop_fd) {
    if (tun_fd < 0 || tun_fd >= FD_SETSIZE || stop_fd < 0 || stop_fd >= FD_SETSIZE) {
        return JNI_FALSE;
    }

    jclass type = (*env)->GetObjectClass(env, tunnel);
    jmethodID protect = (*env)->GetMethodID(env, type, "protectSocket", "(I)Z");
    if (protect == NULL) return JNI_FALSE;
    jmethodID report = (*env)->GetMethodID(env, type, "reportConnection", "(Ljava/lang/String;IIJJJJ)V");
    if (report == NULL) return JNI_FALSE;
    observer_t observer = {
        .env = env, .tunnel = tunnel, .tun_fd = tun_fd,
        .protect_socket = protect, .report_connection = report,
    };

    sigset_t blocked;
    sigemptyset(&blocked);
    sigaddset(&blocked, SIGPIPE);
    pthread_sigmask(SIG_BLOCK, &blocked, NULL);

    zdtun_callbacks_t callbacks = {
        .send_client = send_to_app,
        .on_socket_open = protect_socket,
        .on_connection_open = open_connection,
        .on_connection_close = close_connection,
    };
    zdtun_t *tun = zdtun_init(&callbacks, &observer);
    if (tun == NULL) return JNI_FALSE;

    char buffer[UINT16_MAX];
    int max_tun_fd = tun_fd > stop_fd ? tun_fd : stop_fd;
    time_t last_purge = 0;
    while (!observer.failed && !(*env)->ExceptionCheck(env)) {
        fd_set readable, writable;
        int max_fd;
        zdtun_fds(tun, &max_fd, &readable, &writable);
        FD_SET(tun_fd, &readable);
        FD_SET(stop_fd, &readable);
        if (max_tun_fd > max_fd) max_fd = max_tun_fd;
        struct timeval timeout = { .tv_sec = 1 };
        int ready = select(max_fd + 1, &readable, &writable, NULL, &timeout);
        if (ready < 0) {
            if (errno == EINTR) continue;
            observer.failed = true;
            break;
        }
        if (FD_ISSET(stop_fd, &readable)) break;

        if (ready > 0) zdtun_handle_fd(tun, &readable, &writable);
        if (FD_ISSET(tun_fd, &readable) && !observer.failed && !(*env)->ExceptionCheck(env)) {
            ssize_t length = read(tun_fd, buffer, sizeof(buffer));
            if (length > 0) forward_from_app(tun, buffer, (uint16_t) length);
            else if (length == 0 || (errno != EINTR && errno != EAGAIN)) observer.failed = true;
        }

        struct timespec monotonic = {0};
        clock_gettime(CLOCK_MONOTONIC, &monotonic);
        if (monotonic.tv_sec != last_purge) {
            zdtun_purge_expired(tun);
            last_purge = monotonic.tv_sec;
        }
    }

    observer.closing = true;
    zdtun_finalize(tun);
    return !observer.failed;
}
