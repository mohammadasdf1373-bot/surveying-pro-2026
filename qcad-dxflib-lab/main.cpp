#include <fstream>
#include <iostream>
#include <string>
#include "dl_dxf.h"
#include "dl_creationadapter.h"

struct Counts : public DL_CreationAdapter {
    unsigned long long line=0, polyline=0, vertex=0, arc=0, circle=0, ellipse=0;
    unsigned long long spline=0, insert=0, text=0, mtext=0, hatch=0, point=0;
    void addLine(const DL_LineData&) override { ++line; }
    void addPolyline(const DL_PolylineData&) override { ++polyline; }
    void addVertex(const DL_VertexData&) override { ++vertex; }
    void addArc(const DL_ArcData&) override { ++arc; }
    void addCircle(const DL_CircleData&) override { ++circle; }
    void addEllipse(const DL_EllipseData&) override { ++ellipse; }
    void addSpline(const DL_SplineData&) override { ++spline; }
    void addInsert(const DL_InsertData&) override { ++insert; }
    void addText(const DL_TextData&) override { ++text; }
    void addMText(const DL_MTextData&) override { ++mtext; }
    void addHatch(const DL_HatchData&) override { ++hatch; }
    void addPoint(const DL_PointData&) override { ++point; }
};

int main(int argc, char** argv) {
    if (argc != 2) {
        std::cerr << "usage: qcad_dxf_probe <file.dxf>\\n";
        return 2;
    }
    std::ifstream input(argv[1], std::ios::in | std::ios::binary);
    if (!input) {
        std::cerr << "cannot_open_input\\n";
        return 3;
    }
    DL_Dxf parser;
    Counts counts;
    const bool ok = parser.in(input, &counts);
    std::cout << "{\\"ok\\":" << (ok ? "true" : "false")
              << ",\\"LINE\\":" << counts.line
              << ",\\"POLYLINE\\":" << counts.polyline
              << ",\\"VERTEX\\":" << counts.vertex
              << ",\\"ARC\\":" << counts.arc
              << ",\\"CIRCLE\\":" << counts.circle
              << ",\\"ELLIPSE\\":" << counts.ellipse
              << ",\\"SPLINE\\":" << counts.spline
              << ",\\"INSERT\\":" << counts.insert
              << ",\\"TEXT\\":" << counts.text
              << ",\\"MTEXT\\":" << counts.mtext
              << ",\\"HATCH\\":" << counts.hatch
              << ",\\"POINT\\":" << counts.point << "}\\n";
    return ok ? 0 : 4;
}
