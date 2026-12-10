#include <jni.h>
#include <QApplication>
#include <QCoreApplication>
#include <QFileInfo>
#include <QVariantMap>
#include "RDocument.h"
#include "RMemoryStorage.h"
#include "RSpatialIndexSimple.h"
#include "RDxfImporter.h"
#include "RSettings.h"

// This JNI entry point deliberately uses QCAD's own RDxfImporter.
// Runtime invocation is gated until the Qt Android application bootstrap
// is integrated; this file first proves the complete native Android link.
extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_QcadNative_importProbe(JNIEnv* env, jclass, jstring path) {
    const char* raw = env->GetStringUTFChars(path, nullptr);
    const QString fileName = QString::fromUtf8(raw);
    env->ReleaseStringUTFChars(path, raw);
    if (!QCoreApplication::instance()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Qt application bootstrap required\"}");
    }
    if (!QFileInfo::exists(fileName)) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"file not found\"}");
    }
    RSettings::setNoWrite(true);
    QString result;
    {
        auto* storage = new RMemoryStorage();
        auto* spatialIndex = new RSpatialIndexSimple();
        RDocument document(*storage, *spatialIndex);
        RDxfImporter importer(document);
        const bool ok = importer.importFile(fileName, QString(), QVariantMap());
        result = ok
            ? QStringLiteral("{\"ok\":true,\"engine\":\"QCAD_RDxfImporter\",\"entities\":%1}")
                  .arg(storage->queryAllEntities(false, true).size())
            : QStringLiteral("{\"ok\":false,\"engine\":\"QCAD_RDxfImporter\",\"error\":\"import failed\"}");
    }
    RSettings::uninit();
    return env->NewStringUTF(result.toUtf8().constData());
}
