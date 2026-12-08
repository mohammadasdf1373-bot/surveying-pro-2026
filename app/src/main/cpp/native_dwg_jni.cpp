#include <jni.h>
#include <dwg.h>
extern "C" {
#include <bits.h>
#include <out_dxf.h>
}
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

namespace {
std::atomic<unsigned long> g_outputCounter{0};

jstring toJava(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

std::string jsonEscape(const std::string& value) {
    std::string out;
    out.reserve(value.size() + 8);
    for (unsigned char ch : value) {
        switch (ch) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (ch < 0x20) out += '?';
                else out += static_cast<char>(ch);
        }
    }
    return out;
}

std::string errorJson(const char* stage, int readError, int writeError,
                      int systemErrno, const std::string& detail) {
    return std::string("{\"ok\":false,\"stage\":\"") + stage +
        "\",\"read_error\":" + std::to_string(readError) +
        ",\"write_error\":" + std::to_string(writeError) +
        ",\"errno\":" + std::to_string(systemErrno) +
        ",\"system_error\":\"" + jsonEscape(detail) + "\"}";
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_dwg_NativeDwgBridge_convertDwg(
    JNIEnv* env, jclass, jstring inputValue, jstring cacheDirValue) {
    if (inputValue == nullptr || cacheDirValue == nullptr) {
        return toJava(env, errorJson("arguments", -1, -1, EINVAL, "Input path or cache directory is empty"));
    }

    const char* inputChars = env->GetStringUTFChars(inputValue, nullptr);
    if (inputChars == nullptr)
        return toJava(env, errorJson("jni_input", -1, -1, ENOMEM, "Cannot read input path from Kotlin"));

    const char* cacheChars = env->GetStringUTFChars(cacheDirValue, nullptr);
    if (cacheChars == nullptr) {
        env->ReleaseStringUTFChars(inputValue, inputChars);
        return toJava(env, errorJson("jni_cache", -1, -1, ENOMEM, "Cannot read cache directory from Kotlin"));
    }

    const std::string inputPath(inputChars);
    const std::string cacheDir(cacheChars);
    env->ReleaseStringUTFChars(inputValue, inputChars);
    env->ReleaseStringUTFChars(cacheDirValue, cacheChars);

    struct stat cacheInfo {};
    if (stat(cacheDir.c_str(), &cacheInfo) != 0) {
        const int e = errno;
        return toJava(env, errorJson("cache_dir", -1, -1, e, std::strerror(e)));
    }
    if (!S_ISDIR(cacheInfo.st_mode)) {
        return toJava(env, errorJson("cache_dir", -1, -1, ENOTDIR, std::strerror(ENOTDIR)));
    }
    if (access(cacheDir.c_str(), W_OK | X_OK) != 0) {
        const int e = errno;
        return toJava(env, errorJson("cache_permission", -1, -1, e, std::strerror(e)));
    }

    Dwg_Data data{};
    const int readError = dwg_read_file(inputPath.c_str(), &data);
    if (readError >= DWG_ERR_CRITICAL) {
        dwg_free(&data);
        return toJava(env, errorJson("dwg_read", readError, -1, 0,
                                    "LibreDWG reported a critical DWG read error"));
    }

    const unsigned long sequence = g_outputCounter.fetch_add(1);
    const std::string outputPath = cacheDir + "/surveyingpro-dwg-" +
        std::to_string(static_cast<long long>(getpid())) + "-" +
        std::to_string(sequence) + ".dxf";

    errno = 0;
    FILE* output = std::fopen(outputPath.c_str(), "wb");
    if (output == nullptr) {
        const int e = errno;
        dwg_free(&data);
        return toJava(env, errorJson("output_open", readError, -1, e, std::strerror(e)));
    }

    Bit_Chain chain{};
    chain.fh = output;
    chain.version = data.header.version;
    chain.from_version = data.header.version;
    chain.codepage = data.header.codepage;
    chain.opts = data.opts;

    const int writeError = dwg_write_dxf(&chain, &data);
    const int flushResult = std::fflush(output);
    const int streamError = std::ferror(output);
    const int flushErrno = flushResult != 0 ? errno : 0;
    const int closeResult = std::fclose(output);
    const int closeErrno = closeResult != 0 ? errno : 0;

    // LibreDWG's DXF writer returns 0 on success and 1 on failure.
    const bool ok = writeError == 0 && flushResult == 0 &&
                    streamError == 0 && closeResult == 0;
    if (!ok) {
        std::remove(outputPath.c_str());
        dwg_free(&data);
        const int e = flushErrno ? flushErrno : closeErrno;
        const std::string detail = e ? std::strerror(e) :
            (streamError ? "Output stream reported an I/O error" :
             "LibreDWG DXF writer returned a failure code");
        return toJava(env, errorJson("dxf_write", readError, writeError, e, detail));
    }

    dwg_free(&data);
    return toJava(env, std::string("{\"ok\":true,\"stage\":\"complete\",\"read_error\":") +
        std::to_string(readError) + ",\"write_error\":" + std::to_string(writeError) +
        ",\"output_path\":\"" + jsonEscape(outputPath) + "\"}");
}
