#include <jni.h>
#include <QCoreApplication>
#include <QFileInfo>
#include <QVariantMap>
#include <mutex>
#include "RDocument.h"
#include "RMemoryStorage.h"
#include "RSpatialIndexSimple.h"
#include "RDxfImporter.h"
#include "RSettings.h"

static QCoreApplication* g_qtApplication = nullptr;
static std::mutex g_qcadMutex;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_surveyingpro_QcadNative_initializeNative(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_qcadMutex);
    if (g_qtApplication != nullptr) return JNI_TRUE;
    static int argc = 1;
    static char appName[] = "SurveyingPro";
    static char* argv[] = { appName, nullptr };
    g_qtApplication = new QCoreApplication(argc, argv);
    RSettings::setNoWrite(true);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_QcadNative_importProbe(JNIEnv* env, jobject, jstring path) {
    if (g_qtApplication == nullptr) return env->NewStringUTF("{\"ok\":false,\"error\":\"Qt core is not initialized\"}");
    const char* raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) return env->NewStringUTF("{\"ok\":false,\"error\":\"invalid path\"}");
    const QString fileName = QString::fromUtf8(raw);
    env->ReleaseStringUTFChars(path, raw);
    if (!QFileInfo::exists(fileName)) return env->NewStringUTF("{\"ok\":false,\"error\":\"file not found\"}");

    std::lock_guard<std::mutex> lock(g_qcadMutex);
    RMemoryStorage* storage = new RMemoryStorage();
    RSpatialIndexSimple* spatialIndex = new RSpatialIndexSimple();
    RDocument* document = new RDocument(*storage, *spatialIndex);
    RDxfImporter importer(*document);
    const bool ok = importer.importFile(fileName, QString(), QVariantMap());
    const int count = ok ? storage->queryAllEntities(false, true).size() : 0;
    const QString result = ok
        ? QStringLiteral("{\\"ok\\":true,\\"engine\\":\\"QCAD_RDxfImporter\\",\\"entities\\":%1}").arg(count)
        : QStringLiteral("{\\"ok\\":false,\\"engine\\":\\"QCAD_RDxfImporter\\",\\"error\\":\\"import failed\\"}");
    delete document;
    delete spatialIndex;
    delete storage;
    return env->NewStringUTF(result.toUtf8().constData());
}
