// JNI binding for com.saschah.opennodal.core.AndroidNativeCore (shared/androidMain).
//
// Kept as thin as the C API it wraps: every function here converts arguments,
// calls one os_* function and converts the result back.
#include <jni.h>

#include <string>
#include <vector>

#include "opennodal/opennodal.h"

namespace {

std::string str(JNIEnv* env, jstring s) {
  if (!s) return {};
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string out(c ? c : "");
  if (c) env->ReleaseStringUTFChars(s, c);
  return out;
}

// The core may report progress from its worker threads, not only the one that
// called os_stitch: so the sink is a global reference, and a thread the VM does
// not know is attached for the call and detached after it.
struct ProgressCtx {
  JavaVM* vm;
  jobject sink;  // global ref
  jmethodID onProgress;
};

int progressThunk(void* user, double fraction, const char* stage) {
  auto* ctx = static_cast<ProgressCtx*>(user);
  if (!ctx->sink || !ctx->onProgress) return 0;
  JNIEnv* env = nullptr;
  bool attached = false;
  if (ctx->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
    if (ctx->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return 0;
    attached = true;
  }
  jstring jstage = env->NewStringUTF(stage ? stage : "");
  jboolean cancel = env->CallBooleanMethod(ctx->sink, ctx->onProgress, fraction, jstage);
  env->DeleteLocalRef(jstage);
  int rc = cancel ? 1 : 0;
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    rc = 1;
  }
  if (attached) ctx->vm->DetachCurrentThread();
  return rc;
}

}  // namespace

#define JNI_FN(name) Java_com_saschah_opennodal_core_AndroidNativeCore_##name

extern "C" {

JNIEXPORT jstring JNICALL JNI_FN(version)(JNIEnv* env, jclass) {
  return env->NewStringUTF(os_version());
}

JNIEXPORT jdoubleArray JNICALL JNI_FN(planTargets)(JNIEnv* env, jclass, jdouble hfov, jdouble vfov,
                                                    jdouble overlap, jint zenith, jint nadir, jint version) {
  int n = os_plan_targets_v(version, hfov, vfov, overlap, zenith, nadir, nullptr, 0);
  std::vector<os_target> t(n > 0 ? n : 0);
  if (n > 0) os_plan_targets_v(version, hfov, vfov, overlap, zenith, nadir, t.data(), n);
  std::vector<jdouble> flat;
  flat.reserve(t.size() * 4);
  for (const auto& x : t) {
    flat.push_back(x.yaw_deg);
    flat.push_back(x.pitch_deg);
    flat.push_back(x.row);
    flat.push_back(x.index_in_row);
  }
  jdoubleArray out = env->NewDoubleArray((jsize)flat.size());
  env->SetDoubleArrayRegion(out, 0, (jsize)flat.size(), flat.data());
  return out;
}

// opts: output_width, preview, recenter_yaw, use_imu_prior, seam_mode, photometric,
//       blend_bands, pole_blend, fill_nadir, jpeg_quality, num_threads, max_registration_pixels
JNIEXPORT jint JNICALL JNI_FN(stitch)(JNIEnv* env, jclass, jstring sessionDir, jstring outputPath,
                                      jintArray opts, jstring software, jstring debugDir,
                                      jobject sink) {
  os_stitch_options o;
  os_default_stitch_options(&o);
  if (opts && env->GetArrayLength(opts) >= 12) {
    jint v[12];
    env->GetIntArrayRegion(opts, 0, 12, v);
    o.output_width = v[0];
    o.preview = v[1];
    o.recenter_yaw = v[2];
    o.use_imu_prior = v[3];
    o.seam_mode = v[4];
    o.photometric = v[5];
    o.blend_bands = v[6];
    o.pole_blend = v[7];
    o.fill_nadir = v[8];
    o.jpeg_quality = v[9];
    o.num_threads = v[10];
    o.max_registration_pixels = v[11];
    if (env->GetArrayLength(opts) >= 13) {
      jint hq = 0;
      env->GetIntArrayRegion(opts, 12, 1, &hq);
      o.high_quality = hq;
    }
  }
  std::string sw = str(env, software), dbg = str(env, debugDir);
  if (software) o.software = sw.c_str();
  if (debugDir) o.debug_dir = dbg.c_str();

  ProgressCtx ctx{nullptr, nullptr, nullptr};
  env->GetJavaVM(&ctx.vm);
  jmethodID onReport = nullptr;
  if (sink) {
    ctx.sink = env->NewGlobalRef(sink);
    jclass cls = env->GetObjectClass(sink);
    ctx.onProgress = env->GetMethodID(cls, "onProgress", "(DLjava/lang/String;)Z");
    onReport = env->GetMethodID(cls, "onReport", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cls);
    if (!ctx.onProgress || !onReport) {
      env->ExceptionClear();
      env->DeleteGlobalRef(ctx.sink);
      ctx.sink = nullptr;
    }
  }
  std::vector<char> report(1 << 20, 0);
  std::string dir = str(env, sessionDir), out = str(env, outputPath);
  int rc = os_stitch(dir.c_str(), out.c_str(), &o, progressThunk, &ctx, report.data(), (int)report.size());
  if (ctx.sink && onReport) {
    jstring j = env->NewStringUTF(report.data());
    env->CallVoidMethod(sink, onReport, j);
    env->DeleteLocalRef(j);
    if (env->ExceptionCheck()) env->ExceptionClear();
  }
  if (ctx.sink) env->DeleteGlobalRef(ctx.sink);
  return rc;
}

JNIEXPORT jint JNICALL JNI_FN(prepareFrame)(JNIEnv* env, jclass, jstring path, jint width, jint height,
                                            jint numThreads) {
  os_stitch_options o;
  os_default_stitch_options(&o);
  o.num_threads = numThreads;
  std::string p = str(env, path);
  return os_prepare_frame(p.c_str(), width, height, &o);
}

// Returns {inliers, w, x, y, z, parallax_deg, parallax_matches, matches}; inliers <= 0 means not registered.
JNIEXPORT jdoubleArray JNICALL JNI_FN(registerPair)(JNIEnv* env, jclass, jstring frameA, jdoubleArray qA,
                                                     jstring frameB, jdoubleArray qB, jint width, jint height,
                                                     jdouble focalPx, jdouble windowDeg) {
  double a[4], b[4];
  env->GetDoubleArrayRegion(qA, 0, 4, a);
  env->GetDoubleArrayRegion(qB, 0, 4, b);
  std::string pa = str(env, frameA), pb = str(env, frameB);
  os_registration out;
  int n = os_register_pair_ex(pa.c_str(), a, pb.c_str(), b, width, height, focalPx, windowDeg, &out);
  jdoubleArray r = env->NewDoubleArray(8);
  double v[8] = {(double)n, out.q_b[0], out.q_b[1], out.q_b[2], out.q_b[3], out.parallax_deg,
                 (double)out.parallax_matches, (double)out.matches};
  env->SetDoubleArrayRegion(r, 0, 8, v);
  return r;
}

// The factor on focalPx, or 0 when the pictures cannot tell.
JNIEXPORT jdouble JNICALL JNI_FN(measureFocal)(JNIEnv* env, jclass, jbyteArray grayA, jdoubleArray qA, jbyteArray grayB,
                                               jdoubleArray qB, jint width, jint height, jdouble focalPx) {
  const jsize n = width * height;
  if (n <= 0 || env->GetArrayLength(grayA) < n || env->GetArrayLength(grayB) < n) return 0;
  std::vector<uint8_t> ga(n), gb(n);
  env->GetByteArrayRegion(grayA, 0, n, reinterpret_cast<jbyte*>(ga.data()));
  env->GetByteArrayRegion(grayB, 0, n, reinterpret_cast<jbyte*>(gb.data()));
  double a[4], b[4], scale = 0;
  env->GetDoubleArrayRegion(qA, 0, 4, a);
  env->GetDoubleArrayRegion(qB, 0, 4, b);
  return os_measure_focal(ga.data(), a, gb.data(), b, width, height, focalPx, &scale) > 0 ? scale : 0;
}

JNIEXPORT jlong JNICALL JNI_FN(simOpen)(JNIEnv* env, jclass, jstring path, jint width, jint height,
                                        jdouble hfov, jdouble vignetting, jdouble noise,
                                        jint quality) {
  os_sim_options o{};
  o.width = width;
  o.height = height;
  o.hfov_deg = hfov;
  o.vignetting = vignetting;
  o.noise_sigma = noise;
  o.jpeg_quality = quality;
  std::string p = str(env, path);
  return reinterpret_cast<jlong>(os_sim_open(p.c_str(), &o));
}

JNIEXPORT void JNICALL JNI_FN(simClose)(JNIEnv*, jclass, jlong h) {
  os_sim_close(reinterpret_cast<os_sim*>(h));
}

JNIEXPORT jint JNICALL JNI_FN(simRenderRgba)(JNIEnv* env, jclass, jlong h, jdoubleArray q,
                                             jdouble exposure, jint w, jint hgt, jbyteArray out) {
  if (!h || !q || !out || env->GetArrayLength(q) < 4) return OS_ERR_ARGS;
  if (env->GetArrayLength(out) < (jsize)w * hgt * 4) return OS_ERR_ARGS;
  jdouble qq[4];
  env->GetDoubleArrayRegion(q, 0, 4, qq);
  jbyte* buf = env->GetByteArrayElements(out, nullptr);
  int rc = os_sim_render_rgba(reinterpret_cast<os_sim*>(h), qq, exposure, w, hgt,
                              reinterpret_cast<uint8_t*>(buf));
  env->ReleaseByteArrayElements(out, buf, 0);
  return rc;
}

JNIEXPORT jint JNICALL JNI_FN(simCaptureJpeg)(JNIEnv* env, jclass, jlong h, jdoubleArray q,
                                              jdouble exposure, jstring path) {
  if (!h || !q || env->GetArrayLength(q) < 4) return OS_ERR_ARGS;
  jdouble qq[4];
  env->GetDoubleArrayRegion(q, 0, 4, qq);
  std::string p = str(env, path);
  return os_sim_capture_jpeg(reinterpret_cast<os_sim*>(h), qq, exposure, p.c_str());
}

JNIEXPORT jint JNICALL JNI_FN(equirectToCube)(JNIEnv* env, jclass, jstring path, jint faceSize,
                                              jstring prefix) {
  std::string p = str(env, path), pre = str(env, prefix);
  return os_equirect_to_cube(p.c_str(), faceSize, pre.c_str());
}

}  // extern "C"
