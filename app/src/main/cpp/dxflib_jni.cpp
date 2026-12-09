#include <jni.h>
#include <fstream>
#include <sstream>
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_DxflibNative_parseFile(JNIEnv* env, jobject, jstring path) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    std::ifstream input(p, std::ios::in | std::ios::binary);
    env->ReleaseStringUTFChars(path, p);
    if (!input) return env->NewStringUTF("{\"ok\":false,\"error\":\"cannot_open_input\"}");
    DL_Dxf parser;
    Counts c;
    bool ok = parser.in(input, &c);
    std::ostringstream out;
    out << "{\"ok\":" << (ok ? "true" : "false")
        << ",\"LINE\":" << c.line << ",\"POLYLINE\":" << c.polyline
        << ",\"VERTEX\":" << c.vertex << ",\"ARC\":" << c.arc
        << ",\"CIRCLE\":" << c.circle << ",\"ELLIPSE\":" << c.ellipse
        << ",\"SPLINE\":" << c.spline << ",\"INSERT\":" << c.insert
        << ",\"TEXT\":" << c.text << ",\"MTEXT\":" << c.mtext
        << ",\"HATCH\":" << c.hatch << ",\"POINT\":" << c.point << "}";
    return env->NewStringUTF(out.str().c_str());
}
