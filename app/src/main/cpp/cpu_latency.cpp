#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <errno.h>
#include <unistd.h>
#include <atomic>
#include <android/log.h>

#define TAG "CpuLatency"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* Result codes -- keep in sync with MainActivity.VAL_* */
#define RES_NA     (-1)  /* pin failed: CPU is outside the process cpuset (EINVAL/EPERM) */
#define RES_ERR    (-2)  /* pinned, but the sample was contaminated or timed out        */
#define RES_ABORT  (-4)  /* the run was stopped (button / activity left the foreground) */

/* ── Configuration ──────────────────────────────────────────────────── */
#define ROUNDS_PER_SAMPLE  500   /* ping-pong rounds per timed sample        */
#define WARMUP_SAMPLES     500   /* warmup samples, not measured             */
#define PASSES             5     /* measurement passes, the best one is kept */
#define MIN_SAMPLES        10    /* floor for iterations/PASSES              */

/* A healthy round trip is tens to hundreds of ns. Anything that waits longer
   than this means the peer thread is gone or was descheduled for good. */
#define SPIN_TIMEOUT_NS    (20LL * 1000 * 1000)      /* per sample, client side */
#define SERVER_TIMEOUT_NS  (2000LL * 1000 * 1000)    /* per sample, server side */

#define PIN_RETRIES        8
#define PIN_RETRY_NS       250000L                   /* 250 us between retries  */

static std::atomic<bool> g_abort(false);

static inline bool aborted() { return g_abort.load(std::memory_order_relaxed); }

/* ── Time ───────────────────────────────────────────────────────────── */

static int64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void sleep_ns(long ns) {
    struct timespec ts;
    ts.tv_sec = ns / 1000000000L;
    ts.tv_nsec = ns % 1000000000L;
    nanosleep(&ts, nullptr);
}

/* ── Affinity ───────────────────────────────────────────────────────── */

/* Pin the calling thread to one CPU. Returns 0 or the errno value. */
static int pin_thread(int cpu) {
    if (cpu < 0 || cpu >= CPU_SETSIZE) return EINVAL;
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        int e = errno;
        LOGE("sched_setaffinity(C%d) failed: %s (errno=%d)", cpu, strerror(e), e);
        return e;
    }
    return 0;
}

/* Pin and prove we really run there. The vendor scheduler keeps rewriting
   thread affinity, so a single sched_setaffinity() is not enough: it must
   land and stay. Returns 0 or an errno (EINVAL/EPERM = outside the cpuset,
   EBUSY = the pin landed but the thread kept being moved). */
static int pin_and_verify(int cpu) {
    int rc = 0;
    for (int attempt = 0; attempt < PIN_RETRIES; attempt++) {
        rc = pin_thread(cpu);
        if (rc != 0) return rc;
        sched_yield();
        if (sched_getcpu() == cpu) return 0;
        sleep_ns(PIN_RETRY_NS);
    }
    LOGE("cannot stay on C%d: the scheduler keeps moving this thread", cpu);
    return rc != 0 ? rc : EBUSY;
}

static int err_to_result(int e) {
    /* EINVAL: the mask has no CPU left in the allowed set (cpuset).
       EPERM : no CAP_SYS_NICE and the mask escapes the allowed set. */
    return (e == EINVAL || e == EPERM) ? RES_NA : RES_ERR;
}

/* Save the caller's affinity and put it back on every return path: the JNI
   call runs on a coroutine worker thread that outlives the measurement. */
class AffinityGuard {
public:
    AffinityGuard() : ok_(sched_getaffinity(0, sizeof(set_), &set_) == 0) {}
    ~AffinityGuard() {
        if (ok_) sched_setaffinity(0, sizeof(set_), &set_);
    }
    AffinityGuard(const AffinityGuard &) = delete;
    AffinityGuard &operator=(const AffinityGuard &) = delete;

private:
    cpu_set_t set_{};
    bool ok_;
};

/* Real-time priority, best effort. Never used on a single-CPU cpuset: an RT
   client spinning for a non-RT server on the same core would deadlock. */
class PriorityGuard {
public:
    void raise() {
        if (raised_) return;
        struct sched_param p{};
        p.sched_priority = 1;
        raised_ = sched_setscheduler(0, SCHED_FIFO, &p) == 0;
    }
    ~PriorityGuard() {
        if (!raised_) return;
        struct sched_param p{};
        p.sched_priority = 0;
        sched_setscheduler(0, SCHED_OTHER, &p);
    }
    PriorityGuard() = default;
    PriorityGuard(const PriorityGuard &) = delete;
    PriorityGuard &operator=(const PriorityGuard &) = delete;

private:
    bool raised_ = false;
};

static int allowed_cpu_count() {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) return 1;
    int n = 0;
    for (int i = 0; i < CPU_SETSIZE; i++) {
        if (CPU_ISSET(i, &set)) n++;
    }
    return n > 0 ? n : 1;
}

/* ── Spinning wait ──────────────────────────────────────────────────── */

enum class Wait { Ok, Aborted, Timeout };

/* Spins until *word == want. The abort/deadline checks are throttled to every
   64 spins so the measured round trip stays one store plus one load. */
static Wait wait_for(const std::atomic<int> *word, int want, int64_t deadline_ns) {
    uint32_t spins = 0;
    for (;;) {
        if (word->load(std::memory_order_acquire) == want) return Wait::Ok;
        if ((++spins & 0x3Fu) == 0u) {
            if (aborted()) return Wait::Aborted;
            if (now_ns() > deadline_ns) return Wait::Timeout;
        }
    }
}

/* ── qsort comparator ───────────────────────────────────────────────── */

static int cmp_i64(const void *a, const void *b) {
    int64_t va = *(const int64_t *)a;
    int64_t vb = *(const int64_t *)b;
    return (va > vb) - (va < vb);
}

/* 1st percentile: filters outliers while staying close to the true minimum. */
static int64_t percentile_1(int64_t *values, int n) {
    qsort(values, n, sizeof(int64_t), cmp_i64);
    int idx = n / 100;
    if (idx >= n) idx = n - 1;
    return values[idx];
}

/* ── Server thread ──────────────────────────────────────────────────── */

typedef struct {
    int core_id;
    int nsamples;
    int warmup;
    std::atomic<int> *seq1;
    std::atomic<int> *seq2;
    int pin_rc;   /* 0 = pinned on core_id, else errno                  */
    int srv_cpu;  /* CPU the server actually measured on, -1 = unknown  */
} thread_arg_t;

static void *server_thread(void *arg) {
    auto *a = static_cast<thread_arg_t *>(arg);

    PriorityGuard prio;
    prio.raise();
    a->pin_rc = pin_and_verify(a->core_id);

    /* Even when pinning failed we must keep answering the ping-pong: the client
       is spinning on seq2 and would otherwise wait for the timeout. */
    const int total = a->warmup + a->nsamples;
    for (int m = 0; m < total; m++) {
        if (m == a->warmup) a->srv_cpu = sched_getcpu();
        const int64_t deadline = now_ns() + SERVER_TIMEOUT_NS;
        for (int n = 0; n < ROUNDS_PER_SAMPLE; n++) {
            if (wait_for(a->seq1, n, deadline) != Wait::Ok) {
                LOGI("server C%d: peer stopped or stalled, leaving", a->core_id);
                return nullptr;
            }
            a->seq2->store(n, std::memory_order_release);
        }
    }
    return nullptr;
}

/* ── Client side ────────────────────────────────────────────────────── */

/* Both helpers return 0/-RES_* on failure and a positive duration otherwise. */

static int64_t run_sample(std::atomic<int> *seq1, std::atomic<int> *seq2) {
    const int64_t t0 = now_ns();
    const int64_t deadline = t0 + SPIN_TIMEOUT_NS;
    for (int n = 0; n < ROUNDS_PER_SAMPLE; n++) {
        seq1->store(n, std::memory_order_release);
        const Wait w = wait_for(seq2, n, deadline);
        if (w != Wait::Ok) return (w == Wait::Aborted) ? RES_ABORT : RES_ERR;
    }
    const int64_t dt = now_ns() - t0;
    return dt > 0 ? dt : RES_ERR;
}

static int client_warmup(std::atomic<int> *seq1, std::atomic<int> *seq2) {
    for (int m = 0; m < WARMUP_SAMPLES; m++) {
        if (aborted()) return RES_ABORT;
        seq1->store(-1, std::memory_order_relaxed);
        seq2->store(-1, std::memory_order_relaxed);
        const int64_t dt = run_sample(seq1, seq2);
        if (dt <= 0) return (int)dt;
    }
    return 0;
}

static int64_t measure_pass(std::atomic<int> *seq1, std::atomic<int> *seq2,
                            int src, int nsamples) {
    /* Integrity check: a sample taken on the wrong core is junk. */
    const int actual = sched_getcpu();
    if (actual != src) {
        LOGE("measure_pass: client on C%d, expected C%d", actual, src);
        return RES_ERR;
    }

    int64_t *rtts = (int64_t *)malloc((size_t)nsamples * sizeof(int64_t));
    if (!rtts) return RES_ERR;

    for (int m = 0; m < nsamples; m++) {
        seq1->store(-1, std::memory_order_relaxed);
        seq2->store(-1, std::memory_order_relaxed);
        const int64_t dt = run_sample(seq1, seq2);
        if (dt <= 0) {
            free(rtts);
            return dt;
        }
        rtts[m] = dt;
    }

    const int64_t p1 = percentile_1(rtts, nsamples);
    const int64_t median = rtts[nsamples / 2];
    free(rtts);

    LOGI("    pass: p1=%lld median=%lld", (long long)p1, (long long)median);
    return p1;
}

/* Same-core floor: a dependent store -> load chain on one core, timed as a
   block of ROUNDS_PER_SAMPLE pairs so the clock overhead is amortised the same
   way as the cross-core number. This is the protocol/hardware lower bound. */
static int measure_self(int cpu, int iterations) {
    const int rc = pin_and_verify(cpu);
    if (rc != 0) return err_to_result(rc);

    int nsamples = iterations / PASSES;
    if (nsamples < MIN_SAMPLES) nsamples = MIN_SAMPLES;

    int64_t *times = (int64_t *)malloc((size_t)nsamples * sizeof(int64_t));
    if (!times) return RES_ERR;

    int cell = 0;
    for (int i = 0; i < WARMUP_SAMPLES; i++) {
        __atomic_store_n(&cell, i, __ATOMIC_RELEASE);
        __atomic_load_n(&cell, __ATOMIC_ACQUIRE);
    }

    for (int i = 0; i < nsamples; i++) {
        if (aborted()) {
            free(times);
            return RES_ABORT;
        }
        const int64_t t0 = now_ns();
        for (int n = 0; n < ROUNDS_PER_SAMPLE; n++) {
            __atomic_store_n(&cell, n, __ATOMIC_RELEASE);
            __atomic_load_n(&cell, __ATOMIC_ACQUIRE);
        }
        times[i] = now_ns() - t0;
    }

    const int64_t p1 = percentile_1(times, nsamples);
    free(times);

    /* Ceil so a sub-nanosecond result still reports as 1 instead of "err". */
    int64_t value = (p1 + ROUNDS_PER_SAMPLE - 1) / ROUNDS_PER_SAMPLE;
    if (value <= 0) value = 1;
    LOGI("self C%d: p1=%lld -> %lld ns", cpu, (long long)p1, (long long)value);
    return (int)value;
}

/* ── JNI: get core count ────────────────────────────────────────────── */

extern "C" JNIEXPORT jint JNICALL
Java_com_example_cpulatency_MainActivity_getCpuCoreCount(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)sysconf(_SC_NPROCESSORS_ONLN);
}

/* ── JNI: allowed CPU mask (cpuset) ─────────────────────────────────── */

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_cpulatency_MainActivity_getAllowedCpusMask(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) {
        LOGE("sched_getaffinity failed: %s", strerror(errno));
        return -1; /* unknown */
    }
    jlong mask = 0;
    for (int i = 0; i < 64 && i < CPU_SETSIZE; i++) {
        if (CPU_ISSET(i, &set)) mask |= (1LL << i);
    }
    return mask;
}

/* ── JNI: cooperative cancellation ──────────────────────────────────── */

extern "C" JNIEXPORT void JNICALL
Java_com_example_cpulatency_MainActivity_requestAbort(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    g_abort.store(true, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_cpulatency_MainActivity_clearAbort(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    g_abort.store(false, std::memory_order_relaxed);
}

/* ── JNI: measure one pair ──────────────────────────────────────────── */

extern "C" JNIEXPORT jint JNICALL
Java_com_example_cpulatency_MainActivity_measureOnePair(
        JNIEnv *env, jobject thiz, jint src, jint dst, jint iterations) {
    (void)env;
    (void)thiz;

    /* The caller thread must not stay pinned to src once we return. */
    AffinityGuard affinity;

    if (src < 0 || dst < 0 || src >= CPU_SETSIZE || dst >= CPU_SETSIZE) return RES_ERR;
    if (iterations <= 0) return RES_ERR;
    if (aborted()) return RES_ABORT;

    if (src == dst) return measure_self(src, iterations);

    int per_pass = iterations / PASSES;
    if (per_pass < MIN_SAMPLES) per_pass = MIN_SAMPLES;

    int64_t best = INT64_MAX;
    int last_err = RES_ERR;

    /* No up-front cpuset gate: the vendor scheduler hands each thread its own
       affinity, so a mask read here would reject cores we can actually use.
       The real pin is the judge - it reports N/A only when it truly fails. */
    LOGI("measureOnePair: src=%d dst=%d iter=%d (samples/pass=%d)",
         src, dst, iterations, per_pass);

    for (int pass = 0; pass < PASSES; pass++) {
        if (aborted()) {
            last_err = RES_ABORT;
            break;
        }

        alignas(64) std::atomic<int> seq1(-1);
        alignas(64) std::atomic<int> seq2(-1);

        /* Pin the client BEFORE spawning the server: if this fails there is no
           thread spinning on a protocol nobody will feed. */
        const int pin_rc = pin_and_verify(src);
        if (pin_rc != 0) {
            LOGI("skip C%d->C%d: cannot pin client to C%d (errno=%d)", src, dst, src, pin_rc);
            last_err = err_to_result(pin_rc);
            break;
        }

        thread_arg_t arg{};
        arg.core_id = dst;
        arg.nsamples = per_pass;
        arg.warmup = WARMUP_SAMPLES;
        arg.seq1 = &seq1;
        arg.seq2 = &seq2;
        arg.pin_rc = 0;
        arg.srv_cpu = -1;

        pthread_t srv;
        if (pthread_create(&srv, nullptr, server_thread, &arg) != 0) {
            LOGE("pthread_create failed: %s", strerror(errno));
            last_err = RES_ERR;
            break;
        }

        PriorityGuard prio;
        if (allowed_cpu_count() > 1) prio.raise();

        int64_t pass_result;
        const int warmup_rc = client_warmup(&seq1, &seq2);
        if (warmup_rc != 0) {
            pass_result = warmup_rc;
        } else {
            pass_result = measure_pass(&seq1, &seq2, src, per_pass);
        }

        /* Always returns: the server leaves as soon as g_abort is set or its own
           deadline expires. Never join without a way out of the spin. */
        pthread_join(srv, nullptr);

        if (pass_result <= 0) {
            last_err = (int)pass_result;
            if (pass_result == RES_ABORT) break;
            continue;
        }
        if (arg.pin_rc != 0) {
            LOGE("  server could not pin C%d (errno=%d), pass discarded", dst, arg.pin_rc);
            last_err = err_to_result(arg.pin_rc);
            continue;
        }
        if (arg.srv_cpu != dst) {
            LOGE("  server measured on C%d, expected C%d, pass discarded", arg.srv_cpu, dst);
            last_err = RES_ERR;
            continue;
        }
        if (pass_result < best) best = pass_result;
    }

    if (best == INT64_MAX) return last_err;

    /* One-way = RTT / 2 / rounds */
    const int64_t oneway = best / 2 / ROUNDS_PER_SAMPLE;
    const int result = (oneway > 0 && oneway < 100000000LL) ? (int)oneway : RES_ERR;
    LOGI("  => result: %d ns (best_rtt=%lld)", result, (long long)best);
    return result;
}
