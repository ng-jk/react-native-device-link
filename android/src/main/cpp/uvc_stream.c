// UVC video streaming over Linux usbfs, for UvcCamera.kt.
//
// Android's Java USB API has no isochronous transfers, and most UVC cameras stream
// over isochronous endpoints. This file submits and reaps URBs directly on the file
// descriptor from UsbDeviceConnection (the same thing libusb does on Android), splits
// the stream into UVC payloads and hands every complete frame back to Kotlin.
// Descriptor parsing, format negotiation (probe/commit) and alt-setting selection stay
// in Kotlin, where the Java API already covers them.

#include <android/log.h>
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>

#define TAG "DeviceLinkUvc"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

typedef struct {
  int fd;
  int endpoint;
  int iso;
  int packet_size;       // iso: bytes per packet; bulk: bytes per transfer
  int packets_per_urb;   // iso only
  int urb_count;
  atomic_int running;

  struct usbdevfs_urb **urbs;
  uint8_t **buffers;
  int *in_flight;

  uint8_t *frame;
  int frame_capacity;
  int frame_length;
  int frame_bad;
  int last_fid;

  long long frames;
  long long dropped;
  int leaked;
} Stream;

static void deliver(JNIEnv *env, jobject callback, jmethodID on_frame, Stream *s) {
  if (s->frame_length > 0 && !s->frame_bad) {
    jbyteArray array = (*env)->NewByteArray(env, s->frame_length);
    if (array != NULL) {
      (*env)->SetByteArrayRegion(env, array, 0, s->frame_length, (const jbyte *)s->frame);
      (*env)->CallVoidMethod(env, callback, on_frame, array);
      (*env)->DeleteLocalRef(env, array);
      if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
      s->frames++;
    }
  } else if (s->frame_length > 0) {
    s->dropped++;
  }
  s->frame_length = 0;
  s->frame_bad = 0;
}

// One UVC payload: a header (bHeaderLength, bmHeaderInfo, ...) followed by image data.
static void payload(JNIEnv *env, jobject callback, jmethodID on_frame, Stream *s, const uint8_t *p, int length) {
  if (length < 2) return;
  int header = p[0];
  if (header < 2 || header > length) return;
  int info = p[1];
  int fid = info & 0x01;
  int eof = info & 0x02;
  int error = info & 0x40;

  // A toggled frame id without an end-of-frame bit means the previous frame ended early.
  if (s->last_fid != -1 && fid != s->last_fid && s->frame_length > 0) deliver(env, callback, on_frame, s);
  s->last_fid = fid;

  if (error) s->frame_bad = 1;
  int data = length - header;
  if (data > 0) {
    if (s->frame_length + data > s->frame_capacity) {
      s->frame_bad = 1;
    } else {
      memcpy(s->frame + s->frame_length, p + header, data);
      s->frame_length += data;
    }
  }
  if (eof) deliver(env, callback, on_frame, s);
}

static int submit(Stream *s, int i) {
  struct usbdevfs_urb *urb = s->urbs[i];
  int buffer_length = s->iso ? s->packet_size * s->packets_per_urb : s->packet_size;
  memset(urb, 0, sizeof(*urb) + (s->iso ? s->packets_per_urb * sizeof(struct usbdevfs_iso_packet_desc) : 0));
  urb->type = s->iso ? USBDEVFS_URB_TYPE_ISO : USBDEVFS_URB_TYPE_BULK;
  urb->endpoint = (unsigned char)s->endpoint;
  urb->buffer = s->buffers[i];
  urb->buffer_length = buffer_length;
  urb->usercontext = (void *)(intptr_t)i;
  if (s->iso) {
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->number_of_packets = s->packets_per_urb;
    for (int k = 0; k < s->packets_per_urb; k++) urb->iso_frame_desc[k].length = s->packet_size;
  }
  if (ioctl(s->fd, USBDEVFS_SUBMITURB, urb) < 0) return -errno;
  s->in_flight[i] = 1;
  return 0;
}

static void free_stream(Stream *s) {
  if (s->urbs) for (int i = 0; i < s->urb_count; i++) free(s->urbs[i]);
  if (s->buffers) for (int i = 0; i < s->urb_count; i++) free(s->buffers[i]);
  free(s->urbs);
  free(s->buffers);
  free(s->in_flight);
  free(s->frame);
  free(s);
}

JNIEXPORT jlong JNICALL
Java_expo_modules_devicelink_UvcNative_nativeCreate(JNIEnv *env, jclass clazz, jint fd, jint endpoint, jboolean iso,
                                                     jint packet_size, jint packets_per_urb, jint urb_count,
                                                     jint max_frame_bytes) {
  Stream *s = calloc(1, sizeof(Stream));
  if (s == NULL) return 0;
  s->fd = fd;
  s->endpoint = endpoint;
  s->iso = iso ? 1 : 0;
  s->packet_size = packet_size;
  s->packets_per_urb = iso ? packets_per_urb : 1;
  s->urb_count = urb_count;
  s->last_fid = -1;
  atomic_store(&s->running, 1);
  s->frame_capacity = max_frame_bytes;
  s->frame = malloc(max_frame_bytes);
  s->urbs = calloc(urb_count, sizeof(*s->urbs));
  s->buffers = calloc(urb_count, sizeof(*s->buffers));
  s->in_flight = calloc(urb_count, sizeof(int));
  if (!s->frame || !s->urbs || !s->buffers || !s->in_flight) { free_stream(s); return 0; }
  size_t urb_size = sizeof(struct usbdevfs_urb) + (s->iso ? s->packets_per_urb * sizeof(struct usbdevfs_iso_packet_desc) : 0);
  size_t buffer_size = (size_t)packet_size * s->packets_per_urb;
  for (int i = 0; i < urb_count; i++) {
    s->urbs[i] = calloc(1, urb_size);
    s->buffers[i] = malloc(buffer_size);
    if (!s->urbs[i] || !s->buffers[i]) { free_stream(s); return 0; }
  }
  return (jlong)(intptr_t)s;
}

// Asks a running stream to finish; nativeRun returns soon after. Safe until nativeDestroy.
JNIEXPORT void JNICALL
Java_expo_modules_devicelink_UvcNative_nativeStop(JNIEnv *env, jclass clazz, jlong handle) {
  Stream *s = (Stream *)(intptr_t)handle;
  if (s != NULL) atomic_store(&s->running, 0);
}

// Streams until nativeStop or a device error. Calls callback.onNativeFrame(byte[]) for
// every complete frame. Returns null after a requested stop, otherwise an error message.
JNIEXPORT jstring JNICALL
Java_expo_modules_devicelink_UvcNative_nativeRun(JNIEnv *env, jclass clazz, jlong handle, jobject callback) {
  Stream *s = (Stream *)(intptr_t)handle;
  if (s == NULL) return (*env)->NewStringUTF(env, "Could not allocate USB transfer buffers");
  jclass type = (*env)->GetObjectClass(env, callback);
  jmethodID on_frame = (*env)->GetMethodID(env, type, "onNativeFrame", "([B)V");
  char message[160] = {0};

  for (int i = 0; i < s->urb_count; i++) {
    int result = submit(s, i);
    if (result < 0) {
      snprintf(message, sizeof(message), "Submitting USB transfer %d failed (errno %d)", i, -result);
      atomic_store(&s->running, 0);
      break;
    }
  }

  while (atomic_load(&s->running)) {
    struct pollfd pfd = {.fd = s->fd, .events = POLLOUT};
    int ready = poll(&pfd, 1, 100);
    if (ready < 0 && errno != EINTR) { snprintf(message, sizeof(message), "poll failed (errno %d)", errno); break; }
    if (pfd.revents & (POLLERR | POLLHUP)) { snprintf(message, sizeof(message), "USB camera disconnected"); break; }

    for (;;) {
      struct usbdevfs_urb *urb = NULL;
      if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &urb) < 0) {
        if (errno == EAGAIN) break;
        if (errno == ENODEV) snprintf(message, sizeof(message), "USB camera disconnected");
        else snprintf(message, sizeof(message), "Reaping USB transfer failed (errno %d)", errno);
        atomic_store(&s->running, 0);
        break;
      }
      int i = (int)(intptr_t)urb->usercontext;
      s->in_flight[i] = 0;

      if (urb->status == -ENODEV || urb->status == -ESHUTDOWN) {
        snprintf(message, sizeof(message), "USB camera disconnected");
        atomic_store(&s->running, 0);
        break;
      }
      if (s->iso) {
        for (int k = 0; k < urb->number_of_packets; k++) {
          struct usbdevfs_iso_packet_desc *packet = &urb->iso_frame_desc[k];
          if (packet->status != 0 || packet->actual_length == 0) continue;
          payload(env, callback, on_frame, s, s->buffers[i] + (size_t)k * s->packet_size, (int)packet->actual_length);
        }
      } else if (urb->status == 0) {
        payload(env, callback, on_frame, s, s->buffers[i], urb->actual_length);
      } else if (urb->status == -EPIPE) {
        // Stalled bulk endpoint: clear the halt and keep going.
        unsigned int ep = (unsigned int)s->endpoint;
        ioctl(s->fd, USBDEVFS_CLEAR_HALT, &ep);
      }

      if (!atomic_load(&s->running)) break;
      int result = submit(s, i);
      if (result < 0) {
        snprintf(message, sizeof(message), result == -ENODEV ? "USB camera disconnected" : "Resubmitting USB transfer failed (errno %d)", -result);
        atomic_store(&s->running, 0);
        break;
      }
    }
  }

  // Cancel what is still queued and wait for the kernel to hand every URB back.
  for (int i = 0; i < s->urb_count; i++) if (s->in_flight[i]) ioctl(s->fd, USBDEVFS_DISCARDURB, s->urbs[i]);
  for (int attempts = 0; attempts < 50; attempts++) {
    int pending = 0;
    for (int i = 0; i < s->urb_count; i++) pending += s->in_flight[i];
    if (pending == 0) break;
    struct usbdevfs_urb *urb = NULL;
    if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &urb) == 0) {
      s->in_flight[(int)(intptr_t)urb->usercontext] = 0;
      continue;
    }
    if (errno == ENODEV) break;
    struct pollfd pfd = {.fd = s->fd, .events = POLLOUT};
    poll(&pfd, 1, 20);
  }
  int leaked = 0;
  for (int i = 0; i < s->urb_count; i++) leaked += s->in_flight[i];
  if (leaked > 0) LOGW("%d USB transfers were not returned; leaking their buffers", leaked);

  if (s->frames == 0 && message[0] == 0 && s->dropped > 0) LOGW("Every frame was dropped (%lld)", s->dropped);
  s->leaked = leaked;
  return message[0] ? (*env)->NewStringUTF(env, message) : NULL;
}

// Frees a stream after nativeRun has returned. Buffers the kernel never handed back are leaked.
JNIEXPORT void JNICALL
Java_expo_modules_devicelink_UvcNative_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
  Stream *s = (Stream *)(intptr_t)handle;
  if (s != NULL && s->leaked == 0) free_stream(s);
}
