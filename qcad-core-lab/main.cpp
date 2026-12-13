#include <QApplication>
#include <QTextStream>
#include <QVariantMap>
#include <QString>
#include <QFileInfo>
#include <QElapsedTimer>

#include <sys/resource.h>

#include "RDocument.h"
#include "RMemoryStorage.h"
#include "RSpatialIndexSimple.h"
#include "RDxfImporter.h"
#include "RSettings.h"
#include "RS.h"

int main(int argc, char** argv) {
    // QCAD's importer accesses fonts through Qt GUI facilities even when
    // no drawing widget is created. The offscreen platform keeps this probe
    // headless while providing a valid QGuiApplication instance.
    QApplication app(argc, argv);
    QCoreApplication::setOrganizationName(QStringLiteral("SurveyingPro"));
    QCoreApplication::setOrganizationDomain(QStringLiteral("surveyingpro.local"));
    QCoreApplication::setApplicationName(QStringLiteral("QCADCoreImportProbe"));
    RSettings::setNoWrite(true);

    QTextStream out(stdout);
    QTextStream err(stderr);

    if (argc != 2) {
        err << "usage: qcad_core_import_probe <drawing.dxf>\n";
        RSettings::uninit();
        return 2;
    }

    const QString fileName = QString::fromLocal8Bit(argv[1]);
    const QFileInfo fileInfo(fileName);
    if (!fileInfo.exists() || !fileInfo.isFile()) {
        err << "DXF_file_not_found: " << fileName << "\n";
        RSettings::uninit();
        return 2;
    }

    int result = 0;
    {
        // Keep every QCAD object in this scope. The document and importer
        // must be destroyed before global QCAD settings are uninitialized.
        // RDocument takes ownership of both back-end objects and calls
        // RRequireHeap::doDelete() on them in its destructor. QCAD therefore
        // requires heap-allocated storage and spatial index (not stack objects).
        auto* storage = new RMemoryStorage();
        auto* spatialIndex = new RSpatialIndexSimple();
        RDocument document(*storage, *spatialIndex);
        RDxfImporter importer(document);

        QElapsedTimer importTimer;
        importTimer.start();
        const bool imported = importer.importFile(fileName, QString(), QVariantMap());
        const qint64 importMs = importTimer.elapsed();

        if (!imported) {
            err << "QCAD_RDxfImporter_failed: " << fileName << "\n";
            result = 3;
        } else {
            const auto count = [storage](RS::EntityType type) -> int {
                return storage->queryAllEntities(false, true, type).size();
            };

            const int lineCount = count(RS::EntityLine);
            const int polylineCount = count(RS::EntityPolyline);
            const int circleCount = count(RS::EntityCircle);
            const int arcCount = count(RS::EntityArc);
            const int splineCount = count(RS::EntitySpline);
            const int textCount = count(RS::EntityText);
            const int hatchCount = count(RS::EntityHatch);
            const int insertCount = count(RS::EntityBlockRef);
            const int totalEntities = storage->queryAllEntities(false, true).size();

            struct rusage usage {};
            long peakRssKb = -1;
            if (getrusage(RUSAGE_SELF, &usage) == 0) {
                // Linux reports ru_maxrss in KiB.
                peakRssKb = usage.ru_maxrss;
            }

            out << "{"
                << "\"ok\":true,"
                << "\"engine\":\"QCAD_RDxfImporter\","
                << "\"file_bytes\":" << fileInfo.size() << ","
                << "\"import_ms\":" << importMs << ","
                << "\"peak_rss_kb\":" << peakRssKb << ","
                << "\"total_entities\":" << totalEntities << ","
                << "\"LINE\":" << lineCount << ","
                << "\"POLYLINE\":" << polylineCount << ","
                << "\"CIRCLE\":" << circleCount << ","
                << "\"ARC\":" << arcCount << ","
                << "\"SPLINE\":" << splineCount << ","
                << "\"TEXT\":" << textCount << ","
                << "\"HATCH\":" << hatchCount << ","
                << "\"INSERT\":" << insertCount << ","
                << "\"layers\":" << storage->queryAllLayers().size() << ","
                << "\"blocks\":" << storage->queryAllBlocks().size()
                << "}" << Qt::endl;
        }
    }

    // All importer/document/storage instances have now been destroyed.
    RSettings::uninit();
    return result;
}
