#include <jni.h>
#include <QCoreApplication>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QVariantMap>
#include <algorithm>
#include <cmath>
#include <mutex>
#include "RDocument.h"
#include "RMemoryStorage.h"
#include "RSpatialIndexSimple.h"
#include "RDxfImporter.h"
#include "RSettings.h"
#include "REntity.h"
#include "RShape.h"
#include "RPolyline.h"
#include "RHatchEntity.h"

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
    if (g_qtApplication == nullptr)
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Qt core is not initialized\"}");
    const char* raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) return env->NewStringUTF("{\"ok\":false,\"error\":\"invalid path\"}");
    const QString fileName = QString::fromUtf8(raw);
    env->ReleaseStringUTFChars(path, raw);
    if (!QFileInfo::exists(fileName))
        return env->NewStringUTF("{\"ok\":false,\"error\":\"file not found\"}");
    std::lock_guard<std::mutex> lock(g_qcadMutex);
    RMemoryStorage* storage = new RMemoryStorage();
    RSpatialIndexSimple* spatialIndex = new RSpatialIndexSimple();
    RDocument* document = new RDocument(*storage, *spatialIndex);
    RDxfImporter importer(*document);
    const bool ok = importer.importFile(fileName, QString(), QVariantMap());
    const int count = ok ? storage->queryAllEntities(false, true).size() : 0;
    const QString result = ok
        ? QStringLiteral("{\"ok\":true,\"engine\":\"QCAD_RDxfImporter\",\"entities\":%1}").arg(count)
        : QStringLiteral("{\"ok\":false,\"engine\":\"QCAD_RDxfImporter\",\"error\":\"import failed\"}");
    delete document;
    delete spatialIndex;
    delete storage;
    return env->NewStringUTF(result.toUtf8().constData());
}

static QJsonArray polylineCoordinates(const RPolyline& polyline) {
    QJsonArray coordinates;
    const QList<RVector> vertices = polyline.getVertices();
    for (const RVector& point : vertices) {
        if (!point.isValid() || !std::isfinite(point.x) || !std::isfinite(point.y)) continue;
        coordinates.append(point.x);
        coordinates.append(point.y);
    }
    return coordinates;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_QcadNative_importToFile(JNIEnv* env, jobject, jstring inputPath, jstring outputPath) {
    if (g_qtApplication == nullptr)
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Qt core is not initialized\"}");
    const char* rawInput = env->GetStringUTFChars(inputPath, nullptr);
    const char* rawOutput = env->GetStringUTFChars(outputPath, nullptr);
    if (rawInput == nullptr || rawOutput == nullptr) {
        if (rawInput) env->ReleaseStringUTFChars(inputPath, rawInput);
        if (rawOutput) env->ReleaseStringUTFChars(outputPath, rawOutput);
        return env->NewStringUTF("{\"ok\":false,\"error\":\"invalid path\"}");
    }
    const QString input = QString::fromUtf8(rawInput);
    const QString output = QString::fromUtf8(rawOutput);
    env->ReleaseStringUTFChars(inputPath, rawInput);
    env->ReleaseStringUTFChars(outputPath, rawOutput);
    if (!QFileInfo::exists(input))
        return env->NewStringUTF("{\"ok\":false,\"error\":\"input file not found\"}");

    std::lock_guard<std::mutex> lock(g_qcadMutex);
    QFile outputFile(output);
    if (!outputFile.open(QIODevice::WriteOnly | QIODevice::Truncate))
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cannot create geometry stream\"}");

    RMemoryStorage* storage = new RMemoryStorage();
    RSpatialIndexSimple* spatialIndex = new RSpatialIndexSimple();
    RDocument* document = new RDocument(*storage, *spatialIndex);
    RDxfImporter importer(*document);
    const bool imported = importer.importFile(input, QString(), QVariantMap());
    int entityCount = 0;
    int geometryCount = 0;
    if (imported) {
        QList<RObject::Id> ids = document->queryAllEntities(false, false).values();
        std::sort(ids.begin(), ids.end());
        for (RObject::Id id : ids) {
            QSharedPointer<REntity> entity = document->queryEntity(id);
            if (entity.isNull()) continue;
            const QString layer = document->getLayerName(entity->getLayerId());
            QJsonObject record;
            record.insert(QStringLiteral("layer"), layer);
            if (RHatchEntity* hatch = dynamic_cast<RHatchEntity*>(entity.data())) {
                QJsonArray loops;
                const QList<RPolyline> boundaries = hatch->getBoundaryAsPolylines();
                for (const RPolyline& boundary : boundaries) {
                    QJsonArray coords = polylineCoordinates(boundary);
                    if (coords.size() >= 6) loops.append(coords);
                }
                if (!loops.isEmpty()) {
                    record.insert(QStringLiteral("xy"), loops.first());
                    record.insert(QStringLiteral("closed"), true);
                    record.insert(QStringLiteral("hatchLoops"), loops);
                    record.insert(QStringLiteral("hatchPatternName"), hatch->getPatternName());
                    record.insert(QStringLiteral("hatchSolid"), hatch->getPatternName().compare(QStringLiteral("SOLID"), Qt::CaseInsensitive) == 0);
                    const QByteArray line = QJsonDocument(record).toJson(QJsonDocument::Compact) + '\n';
                    if (outputFile.write(line) != line.size()) { outputFile.close(); delete document; delete spatialIndex; delete storage; return env->NewStringUTF("{\"ok\":false,\"error\":\"geometry stream write failed\"}"); }
                    ++geometryCount;
                }
                ++entityCount;
                continue;
            }
            const QList<QSharedPointer<RShape>> shapes = entity->getShapes(RDEFAULT_RBOX, false, true);
            const QList<RPolyline> polylines = RShape::getPolylines(shapes);
            for (const RPolyline& polyline : polylines) {
                QJsonArray coords = polylineCoordinates(polyline);
                if (coords.size() < 4) continue;
                QJsonObject item = record;
                item.insert(QStringLiteral("xy"), coords);
                item.insert(QStringLiteral("closed"), polyline.isClosed());
                const QByteArray line = QJsonDocument(item).toJson(QJsonDocument::Compact) + '\n';
                if (outputFile.write(line) != line.size()) {
                    outputFile.close(); delete document; delete spatialIndex; delete storage;
                    return env->NewStringUTF("{\"ok\":false,\"error\":\"geometry stream write failed\"}");
                }
                ++geometryCount;
            }
            ++entityCount;
        }
    }
    outputFile.flush();
    outputFile.close();
    delete document;
    delete spatialIndex;
    delete storage;
    const QString result = imported
        ? QStringLiteral("{\"ok\":true,\"engine\":\"QCAD_RDxfImporter\",\"entities\":%1,\"geometry\":%2}").arg(entityCount).arg(geometryCount)
        : QStringLiteral("{\"ok\":false,\"engine\":\"QCAD_RDxfImporter\",\"error\":\"import failed\"}");
    return env->NewStringUTF(result.toUtf8().constData());
}
