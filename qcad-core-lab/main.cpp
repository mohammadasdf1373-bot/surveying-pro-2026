#include <QApplication>
#include <QTextStream>
#include <QVariantMap>
#include <QString>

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

    int result = 0;
    {
        // Keep every QCAD object in this scope. In particular, the document
        // must be destroyed before RSettings::uninit() tears down global
        // QCAD settings that its owned objects may consult during teardown.
        RMemoryStorage storage;
        RSpatialIndexSimple spatialIndex;
        RDocument document(storage, spatialIndex);

        // This is QCAD's own importer. It creates QCAD REntity objects and
        // stores them in QCAD's RDocument/RMemoryStorage model.
        RDxfImporter importer(document);
        const QString fileName = QString::fromLocal8Bit(argv[1]);
        if (!importer.importFile(fileName, QString(), QVariantMap())) {
            err << "QCAD_RDxfImporter_failed: " << fileName << "\n";
            result = 3;
        } else {
            const auto count = [&storage](RS::EntityType type) -> int {
                return storage.queryAllEntities(false, true, type).size();
            };

            out << "{"
                << "\"ok\":true,"
                << "\"engine\":\"QCAD_RDxfImporter\","
                << "\"LINE\":" << count(RS::EntityLine) << ","
                << "\"POLYLINE\":" << count(RS::EntityPolyline) << ","
                << "\"CIRCLE\":" << count(RS::EntityCircle) << ","
                << "\"ARC\":" << count(RS::EntityArc) << ","
                << "\"SPLINE\":" << count(RS::EntitySpline) << ","
                << "\"TEXT\":" << count(RS::EntityText) << ","
                << "\"HATCH\":" << count(RS::EntityHatch) << ","
                << "\"INSERT\":" << count(RS::EntityBlockRef) << ","
                << "\"layers\":" << storage.queryAllLayers().size() << ","
                << "\"blocks\":" << storage.queryAllBlocks().size()
                << "}" << Qt::endl;
        }
    }

    // All importer/document/storage instances have now been destroyed.
    RSettings::uninit();
    return result;
}
