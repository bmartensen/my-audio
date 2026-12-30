#include <jni.h>

#include <algorithm>
#include <string>
#include <vector>

#include "AirwindowsEffects.h"
#include "AmpCabinet.h"
#include "CalibrationSession.h"
#include "DawExport.h"
#include "EffectPreview.h"
#include "LiveChain.h"
#include "Log.h"
#include "Mp3Encoder.h"
#include "TransportEngine.h"

namespace {

std::string toString(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

myaudio::TransportEngine &engine() {
    return myaudio::TransportEngine::instance();
}

/** An effect chain encoded by AudioEngine.encodeChain. */
std::vector<myaudio::EffectSlot> readChain(JNIEnv *env, jfloatArray encoded) {
    const jsize count = env->GetArrayLength(encoded);
    std::vector<jfloat> values(count);
    env->GetFloatArrayRegion(encoded, 0, count, values.data());
    return myaudio::decodeEffectChain(values.data(), values.size());
}

/** Track sources from the arrays of AudioEngine.TrackArguments; see there for the layout. */
std::vector<myaudio::TrackSource> readSources(JNIEnv *env, jobjectArray paths, jlongArray frames, jfloatArray parameters,
                                              jobjectArray chains, jobjectArray envelopes, jobjectArray envelopeGains) {
    // Per track: three paths (take, reference, cache), four longs (offset, count-in, shift, latency), five
    // floats and an encoded effect chain; layout must match AudioEngine.TrackArguments.
    constexpr jsize kPaths = 3;
    constexpr jsize kFrames = 4;
    constexpr jsize kStride = 5;
    const jsize count = env->GetArrayLength(paths) / kPaths;
    std::vector<jlong> frameValues(count * kFrames);
    std::vector<jfloat> values(count * kStride);
    env->GetLongArrayRegion(frames, 0, count * kFrames, frameValues.data());
    env->GetFloatArrayRegion(parameters, 0, count * kStride, values.data());
    auto pathAt = [&](jsize index) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(paths, index));
        std::string result = toString(env, value);
        env->DeleteLocalRef(value);
        return result;
    };
    std::vector<myaudio::TrackSource> sources;
    for (jsize i = 0; i < count; ++i) {
        const jfloat *v = values.data() + i * kStride;
        const jlong *f = frameValues.data() + i * kFrames;
        sources.push_back({pathAt(i * kPaths), pathAt(i * kPaths + 1), pathAt(i * kPaths + 2), f[0], f[1],
                           v[0], v[1], v[2], v[3], v[4], {}, {}});
        sources.back().shiftFrames = f[2];
        sources.back().latencyFrames = f[3];
        auto chain = static_cast<jfloatArray>(env->GetObjectArrayElement(chains, i));
        sources.back().effects = readChain(env, chain);
        env->DeleteLocalRef(chain);
        auto pointFrames = static_cast<jlongArray>(env->GetObjectArrayElement(envelopes, i));
        auto pointGains = static_cast<jfloatArray>(env->GetObjectArrayElement(envelopeGains, i));
        const jsize n = env->GetArrayLength(pointFrames);
        std::vector<jlong> positions(n);
        std::vector<jfloat> gains(n);
        env->GetLongArrayRegion(pointFrames, 0, n, positions.data());
        env->GetFloatArrayRegion(pointGains, 0, n, gains.data());
        for (jsize p = 0; p < n; ++p) sources.back().volumeEnvelope.push_back({positions[p], gains[p]});
        env->DeleteLocalRef(pointFrames);
        env->DeleteLocalRef(pointGains);
    }
    return sources;
}

}  // namespace

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_runCalibrationSession(JNIEnv *env, jobject /* this */,
        jint outputDeviceId, jint inputDeviceId, jboolean bluetooth, jboolean handsFreeInput, jint inputChannel) {
    const myaudio::SessionResult result = myaudio::runCalibrationSession(outputDeviceId, inputDeviceId, bluetooth, handsFreeInput,
                                                                         myaudio::toInputChannel(inputChannel));
    // Layout must match SessionMeasurement.fromNative.
    const jdouble values[] = {
            static_cast<jdouble>(result.status),
            static_cast<jdouble>(result.sampleRate),
            static_cast<jdouble>(result.validChirps),
            result.latencyFrames,
            result.chirpSpreadFrames,
            result.minSnrDb,
            result.timestampLatencyFrames,
            static_cast<jdouble>(result.xruns),
            result.outputMMap ? 1.0 : 0.0,
            result.inputMMap ? 1.0 : 0.0,
            static_cast<jdouble>(result.framesPerBurst),
            static_cast<jdouble>(result.outputBufferFrames),
            result.outputExclusive ? 1.0 : 0.0,
            result.inputExclusive ? 1.0 : 0.0,
    };
    const jsize count = sizeof(values) / sizeof(values[0]);
    jdoubleArray array = env->NewDoubleArray(count);
    if (array != nullptr) env->SetDoubleArrayRegion(array, 0, count, values);
    return array;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_setTracks(JNIEnv *env, jobject /* this */, jlong version, jobjectArray paths,
                                                          jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                          jobjectArray envelopes, jobjectArray envelopeGains,
                                                          jfloatArray master) {
    return engine().setTracks(version, readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains),
                              readChain(env, master));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_streamTracks(JNIEnv *env, jobject /* this */, jlong version, jobjectArray paths,
                                                             jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                             jobjectArray envelopes, jobjectArray envelopeGains,
                                                             jfloatArray master, jlong startFrame) {
    return engine().streamTracks(version, readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains),
                                 readChain(env, master), startFrame);
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_announceVersion(JNIEnv * /* env */, jobject /* this */, jlong version) {
    engine().announceVersion(version);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_exportStems(JNIEnv *env, jobject /* this */, jobjectArray paths,
                                                            jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                            jobjectArray envelopes, jobjectArray envelopeGains,
                                                            jlong projectFrames, jobjectArray targets) {
    std::vector<std::string> files;
    for (jsize i = 0; i < env->GetArrayLength(targets); ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(targets, i));
        files.push_back(toString(env, value));
        env->DeleteLocalRef(value);
    }
    return engine().exportStems(readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains), projectFrames,
                                files);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_startPlayback(JNIEnv * /* env */, jobject /* this */, jlong startFrame,
                                                              jint outputDeviceId, jboolean bluetooth) {
    return engine().startPlayback(startFrame, outputDeviceId, bluetooth);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_startRecording(JNIEnv *env, jobject /* this */, jstring path,
                                                               jstring referencePath, jlong startFrame, jlong countInFrames,
                                                               jint outputDeviceId, jint inputDeviceId, jboolean handsFreeInput, jboolean bluetooth,
                                                               jint inputChannel, jint streamPath) {
    return engine().startRecording(toString(env, path), toString(env, referencePath), startFrame, countInFrames,
                                   outputDeviceId, inputDeviceId, handsFreeInput, bluetooth,
                                   myaudio::toInputChannel(inputChannel), myaudio::toStreamPath(streamPath));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_lastStartError(JNIEnv * /* env */, jobject /* this */) {
    return engine().lastStartError();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_startMonitoring(JNIEnv * /* env */, jobject /* this */,
                                                                jint outputDeviceId, jint inputDeviceId,
                                                                jboolean handsFreeInput, jboolean bluetooth,
                                                                jint inputChannel) {
    return engine().startMonitoring(outputDeviceId, inputDeviceId, handsFreeInput, bluetooth,
                                    myaudio::toInputChannel(inputChannel));
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_setMonitorChain(JNIEnv *env, jobject /* this */, jfloatArray chain,
                                                                jfloat gain, jfloat pan, jboolean enabled) {
    // Built here, on the caller's thread: creating effects and estimating level matching must not run in the callback.
    engine().setMonitorChain(std::make_unique<myaudio::LiveChain>(readChain(env, chain), gain, pan, !enabled,
                                                                  myaudio::kProjectSampleRate));
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_setBufferSetting(JNIEnv * /* env */, jobject /* this */, jint setting) {
    myaudio::setBufferSetting(setting);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_currentDeviceIds(JNIEnv *env, jobject /* this */) {
    const auto ids = engine().currentDeviceIds();
    jintArray array = env->NewIntArray(2);
    if (array != nullptr) env->SetIntArrayRegion(array, 0, 2, ids.data());
    return array;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_transportXruns(JNIEnv * /* env */, jobject /* this */) {
    return engine().transportXruns();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_transportReport(JNIEnv *env, jobject /* this */) {
    return env->NewStringUTF(engine().transportReport().c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_stop(JNIEnv * /* env */, jobject /* this */) {
    return engine().stopTransport();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_positionFrames(JNIEnv * /* env */, jobject /* this */) {
    return engine().positionFrames();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_isActive(JNIEnv * /* env */, jobject /* this */) {
    return engine().isActive();
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_setMetronome(JNIEnv * /* env */, jobject /* this */,
                                                             jboolean enabled, jfloat bpm, jfloat volume) {
    engine().setMetronome(enabled, bpm, volume);
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_setMasterVolume(JNIEnv * /* env */, jobject /* this */, jfloat volume) {
    engine().setMasterVolume(volume);
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_releaseRenderedTracks(JNIEnv * /* env */, jobject /* this */) {
    engine().releaseRenderedTracks();
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_takeInputPeak(JNIEnv * /* env */, jobject /* this */) {
    return engine().takeInputPeak();
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_renderedMix(JNIEnv *env, jobject /* this */) {
    const std::vector<float> mix = engine().renderPlayback();
    jfloatArray array = env->NewFloatArray(static_cast<jsize>(mix.size()));
    if (array != nullptr) env->SetFloatArrayRegion(array, 0, static_cast<jsize>(mix.size()), mix.data());
    return array;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_encodeMp3(JNIEnv *env, jobject /* this */, jfloatArray samples,
                                                             jint channels, jint sampleRate) {
    const jsize count = env->GetArrayLength(samples);
    if (channels < 1 || count % channels != 0) return nullptr;
    std::vector<float> values(count);
    env->GetFloatArrayRegion(samples, 0, count, values.data());
    const std::vector<unsigned char> mp3 = myaudio::encodeMp3(values.data(), values.size() / channels, channels, sampleRate);
    if (mp3.empty()) return nullptr;
    jbyteArray array = env->NewByteArray(static_cast<jsize>(mp3.size()));
    if (array != nullptr) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(mp3.size()), reinterpret_cast<const jbyte *>(mp3.data()));
    }
    return array;
}

extern "C" JNIEXPORT void JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_seekPlayback(JNIEnv * /* env */, jobject /* this */, jlong frame) {
    engine().seekPlayback(frame);
}

namespace {

jobjectArray toStringArray(JNIEnv *env, const std::vector<std::string> &values) {
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray array = env->NewObjectArray(static_cast<jsize>(values.size()), stringClass, nullptr);
    for (size_t i = 0; array != nullptr && i < values.size(); ++i) {
        jstring value = env->NewStringUTF(values[i].c_str());
        env->SetObjectArrayElement(array, static_cast<jsize>(i), value);
        env->DeleteLocalRef(value);
    }
    env->DeleteLocalRef(stringClass);
    return array;
}

}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_airwindowsCatalog(JNIEnv *env, jobject /* this */) {
    // Name, category and description per effect, in catalog order (= index).
    std::vector<std::string> values;
    for (const myaudio::AirwindowsInfo &info : myaudio::airwindowsCatalog()) {
        values.emplace_back(info.name);
        values.emplace_back(info.category);
        values.emplace_back(info.description);
    }
    return toStringArray(env, values);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_airwindowsParameterNames(JNIEnv *env, jobject /* this */, jint index) {
    return toStringArray(env, myaudio::airwindowsParameters(index).names);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_airwindowsDefaults(JNIEnv *env, jobject /* this */, jint index) {
    const std::vector<float> defaults = myaudio::airwindowsParameters(index).defaults;
    jfloatArray array = env->NewFloatArray(static_cast<jsize>(defaults.size()));
    if (array != nullptr) env->SetFloatArrayRegion(array, 0, static_cast<jsize>(defaults.size()), defaults.data());
    return array;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_airwindowsDisplay(JNIEnv *env, jobject /* this */, jint index,
                                                                  jfloatArray values) {
    std::vector<float> parameters(env->GetArrayLength(values));
    env->GetFloatArrayRegion(values, 0, static_cast<jsize>(parameters.size()), parameters.data());
    return toStringArray(env, myaudio::airwindowsDisplay(index, parameters));
}

// Effect preview (EffectPreview.h): independent of the transport, so it never disturbs the project mix.

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_previewTrack(JNIEnv *env, jobject /* this */, jobjectArray paths,
                                                             jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                             jobjectArray envelopes, jobjectArray envelopeGains,
                                                             jlong startFrame, jlong lengthFrames) {
    const auto sources = readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains);
    return !sources.empty() && myaudio::EffectPreview::instance().setTrack(sources.front(), startFrame, lengthFrames);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_previewMix(JNIEnv *env, jobject /* this */, jobjectArray paths,
                                                           jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                           jobjectArray envelopes, jobjectArray envelopeGains,
                                                           jlong startFrame, jlong lengthFrames) {
    std::vector<float> left;
    std::vector<float> right;
    engine().loader().excerpt(readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains), startFrame,
                              std::max<jlong>(0, lengthFrames), left, right);
    return myaudio::EffectPreview::instance().setMix(std::move(left), std::move(right));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_previewSamples(JNIEnv *env, jobject /* this */, jfloatArray samples,
                                                               jint channels) {
    const jsize count = env->GetArrayLength(samples);
    if (channels <= 0) return JNI_FALSE;
    std::vector<jfloat> values(count);
    env->GetFloatArrayRegion(samples, 0, count, values.data());
    return myaudio::EffectPreview::instance().setSamples(values.data(), values.size() / channels, channels);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_previewRender(JNIEnv *env, jobject /* this */, jfloatArray chain) {
    const std::vector<float> loop = myaudio::EffectPreview::instance().render(readChain(env, chain));
    jfloatArray array = env->NewFloatArray(static_cast<jsize>(loop.size()));
    if (array != nullptr) env->SetFloatArrayRegion(array, 0, static_cast<jsize>(loop.size()), loop.data());
    return array;
}

// Imported tones (AmpCabinet.h): amp models and cabinet impulse responses.

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_inspectTone(JNIEnv *env, jobject /* this */, jstring path, jint kind) {
    const myaudio::ToneFileInfo info = myaudio::inspectToneFile(toString(env, path), static_cast<myaudio::ToneKind>(kind));
    if (!info.ok) MYAUDIO_LOGW("MyAudioTone", "Rejected tone file: %s", info.error.c_str());
    return toStringArray(env, {info.ok ? "1" : "0", info.error, std::to_string(info.sampleRate),
                               std::to_string(info.frames), info.metadata});
}

extern "C" JNIEXPORT jint JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_loadTone(JNIEnv *env, jobject /* this */, jstring path, jint kind) {
    return myaudio::loadTone(toString(env, path), static_cast<myaudio::ToneKind>(kind));
}

// Export for a DAW session (DawExport.h).

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_exportDawTracks(JNIEnv *env, jobject /* this */, jobjectArray paths,
                                                                jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                                jobjectArray envelopes, jobjectArray envelopeGains,
                                                                jobjectArray renderChains, jobjectArray dryTargets,
                                                                jobjectArray wetTargets) {
    const auto sources = readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains);
    std::vector<std::vector<myaudio::EffectSlot>> render;
    std::vector<std::string> dry, wet;
    for (jsize i = 0; i < env->GetArrayLength(renderChains); ++i) {
        auto chain = static_cast<jfloatArray>(env->GetObjectArrayElement(renderChains, i));
        render.push_back(readChain(env, chain));
        env->DeleteLocalRef(chain);
        auto d = static_cast<jstring>(env->GetObjectArrayElement(dryTargets, i));
        auto w = static_cast<jstring>(env->GetObjectArrayElement(wetTargets, i));
        dry.push_back(toString(env, d));
        wet.push_back(toString(env, w));
        env->DeleteLocalRef(d);
        env->DeleteLocalRef(w);
    }
    std::vector<myaudio::DawTrack> tracks;
    if (!myaudio::exportDawTracks(sources, render, dry, wet, tracks)) return nullptr;
    std::vector<jlong> values;
    for (const auto &t : tracks) values.insert(values.end(), {t.start, t.dryFrames, t.wetFrames, t.channels});
    jlongArray array = env->NewLongArray(static_cast<jsize>(values.size()));
    if (array != nullptr) env->SetLongArrayRegion(array, 0, static_cast<jsize>(values.size()), values.data());
    return array;
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_martensening_my_1audio_audio_NativeAudio_mixLoudness(JNIEnv *env, jobject /* this */, jobjectArray paths,
                                                            jlongArray frames, jfloatArray parameters, jobjectArray chains,
                                                            jobjectArray envelopes, jobjectArray envelopeGains,
                                                            jfloatArray master) {
    return myaudio::mixLoudness(readSources(env, paths, frames, parameters, chains, envelopes, envelopeGains),
                                readChain(env, master));
}
