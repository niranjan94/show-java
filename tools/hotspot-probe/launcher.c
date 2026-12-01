#define _GNU_SOURCE

#include <android/api-level.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <link.h>
#include <malloc.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <unistd.h>

#ifndef HOTSPOT_MAIN_CLASS
#define HOTSPOT_MAIN_CLASS "com/njlabs/showjava/hotspotprobe/HeapProbe"
#endif

static char installed_jvm[PATH_MAX];
static char runtime_jvm[PATH_MAX];
static atomic_flag layout_reported = ATOMIC_FLAG_INIT;

// Android HotSpot ports derive java.home from the loader. Preserve their JDK layout
// while keeping the actual executable code in the package manager's native directory.
static const char *reported_path(const char *name, const char *source) {
    if (name == NULL || strcmp(name, installed_jvm) != 0) {
        return name;
    }
    if (!atomic_flag_test_and_set(&layout_reported)) {
        printf("VM_LAYOUT via=%s installed=%s runtime=%s\n", source, installed_jvm, runtime_jvm);
    }
    return runtime_jvm;
}

int dladdr(const void *address, Dl_info *info) {
    int (*system_dladdr)(const void *, Dl_info *) = dlsym(RTLD_NEXT, "dladdr");
    if (system_dladdr == NULL) {
        return 0;
    }
    int result = system_dladdr(address, info);
    if (result != 0) {
        info->dli_fname = reported_path(info->dli_fname, "dladdr");
    }
    return result;
}

typedef int (*phdr_callback)(struct dl_phdr_info *, size_t, void *);

struct phdr_request {
    phdr_callback callback;
    void *data;
};

static int rewrite_phdr_name(struct dl_phdr_info *info, size_t size, void *data) {
    struct phdr_request *request = data;
    const char *name = reported_path(info->dlpi_name, "dl_iterate_phdr");
    if (name == info->dlpi_name) {
        return request->callback(info, size, request->data);
    }
    struct dl_phdr_info adjusted;
    size_t copied = size < sizeof(adjusted) ? size : sizeof(adjusted);
    memcpy(&adjusted, info, copied);
    adjusted.dlpi_name = name;
    return request->callback(&adjusted, copied, request->data);
}

int dl_iterate_phdr(phdr_callback callback, void *data) {
    int (*system_iterate)(phdr_callback, void *) = dlsym(RTLD_NEXT, "dl_iterate_phdr");
    if (system_iterate == NULL) {
        return 0;
    }
    struct phdr_request request = {callback, data};
    return system_iterate(rewrite_phdr_name, &request);
}

static int write_path(char *output, const char *format, const char *path) {
    int result = snprintf(output, PATH_MAX, format, path);
    return result >= 0 && result < PATH_MAX;
}

int main(int argc, char **argv) {
    if (argc != 5) {
        fprintf(stderr, "Expected parent PID, native directory, runtime home, and worker JAR\n");
        return 2;
    }
    char *end;
    errno = 0;
    long parent = strtol(argv[1], &end, 10);
    if (errno != 0 || *end != '\0' || parent <= 1 || parent > INT_MAX
            || prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) != 0 || getppid() != parent) {
        fprintf(stderr, "Could not bind the child to its parent\n");
        return 2;
    }
    setvbuf(stdout, NULL, _IOLBF, 0);
    printf("CHILD_STARTED pid=%d parent_pid=%ld\n", getpid(), parent);

    char java_home[PATH_MAX];
    char class_path[PATH_MAX];
    char temp_directory[PATH_MAX];
    if (!write_path(installed_jvm, "%s/libjvm.so", argv[2])
            || !write_path(runtime_jvm, "%s/lib/server/libjvm.so", argv[3])
            || !write_path(java_home, "-Djava.home=%s", argv[3])
            || !write_path(temp_directory, "-Djava.io.tmpdir=%s", argv[3])
            || !write_path(class_path, "-Djava.class.path=%s", argv[4])) {
        fprintf(stderr, "HotSpot paths exceed PATH_MAX\n");
        return 2;
    }

    char zlib[PATH_MAX];
    if (!write_path(zlib, "%s/libhotspot_z.so", argv[2])) {
        return 2;
    }
    if (access(zlib, F_OK) == 0) {
        // Termux disables pointer tagging in JLI_Launch, which this JNI launcher bypasses.
        if (android_get_device_api_level() >= 31
                && mallopt(M_BIONIC_SET_HEAP_TAGGING_LEVEL, M_HEAP_TAGGING_LEVEL_NONE) == 0) {
            fprintf(stderr, "Termux HotSpot heap tagging adjustment failed\n");
        }
        if (dlopen(zlib, RTLD_NOW | RTLD_GLOBAL) == NULL) {
            fprintf(stderr, "zlib preload failed: %s\n", dlerror());
            return 3;
        }
    }
    void *library = dlopen(installed_jvm, RTLD_NOW | RTLD_GLOBAL);
    if (library == NULL) {
        fprintf(stderr, "libjvm load failed: %s\n", dlerror());
        return 3;
    }
    jint (*create_vm)(JavaVM **, void **, void *) = dlsym(library, "JNI_CreateJavaVM");
    if (create_vm == NULL) {
        fprintf(stderr, "JNI_CreateJavaVM unavailable: %s\n", dlerror());
        return 3;
    }

    JavaVMOption options[] = {
        {"-Xms64m", NULL},
        {"-Xmx1024m", NULL},
        {"-XX:+UseSerialGC", NULL},
        {"-Xshare:off", NULL},
        {"-XX:-UsePerfData", NULL},
        {"-Dsun.java.launcher.is_altjvm=true", NULL},
        {"-Djava.awt.headless=true", NULL},
        {java_home, NULL},
        {temp_directory, NULL},
        {class_path, NULL},
    };
    printf("OPTIONS -Xms64m -Xmx1024m -XX:+UseSerialGC -Xshare:off -XX:-UsePerfData\n");
    JavaVMInitArgs arguments = {JNI_VERSION_1_6, sizeof(options) / sizeof(options[0]), options, JNI_FALSE};
    JavaVM *vm;
    JNIEnv *env;
    jint status = create_vm(&vm, (void **) &env, &arguments);
    if (status != JNI_OK) {
        fprintf(stderr, "JNI_CreateJavaVM failed with status %d\n", status);
        return 4;
    }

    jclass worker = (*env)->FindClass(env, HOTSPOT_MAIN_CLASS);
    jmethodID main_method = worker == NULL ? NULL : (*env)->GetStaticMethodID(
            env, worker, "main", "([Ljava/lang/String;)V");
    jobjectArray main_args = NULL;
    if (main_method != NULL) {
        jclass string_class = (*env)->FindClass(env, "java/lang/String");
        if (string_class != NULL) {
            main_args = (*env)->NewObjectArray(env, 0, string_class, NULL);
        }
        if (main_args != NULL) {
            (*env)->CallStaticVoidMethod(env, worker, main_method, main_args);
        }
    }
    int exit_code = 0;
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        exit_code = 5;
    } else if (main_args == NULL) {
        exit_code = 5;
    }
    if ((*vm)->DestroyJavaVM(vm) != JNI_OK) {
        return 6;
    }
    return exit_code;
}
