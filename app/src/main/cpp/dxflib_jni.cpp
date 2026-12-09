#include <jni.h>
#include <fstream>
#include <sstream>
#include <vector>
#include <cmath>
#include <iomanip>
#include "dl_dxf.h"
#include "dl_creationadapter.h"

struct Path { std::vector<std::pair<double,double>> pts; bool closed=false; };
struct Geometry : public DL_CreationAdapter {
    std::vector<Path> paths;
    Path poly;
    bool inPoly=false;
    void flushPoly() { if (inPoly && !poly.pts.empty()) paths.push_back(poly); poly=Path(); inPoly=false; }
    void addLine(const DL_LineData& d) override {
        Path p; p.pts.push_back({d.x1,d.y1}); p.pts.push_back({d.x2,d.y2}); paths.push_back(p);
    }
    void addPolyline(const DL_PolylineData& d) override {
        flushPoly(); inPoly=true; poly=Path(); poly.closed=(d.flags & 1)!=0;
    }
    void addVertex(const DL_VertexData& d) override {
        if (inPoly) poly.pts.push_back({d.x,d.y});
    }
    void endSequence() override { flushPoly(); }
    void endEntity() override { }
    void addCircle(const DL_CircleData& d) override {
        Path p; p.closed=true;
        const int n=72;
        for(int i=0;i<n;i++){ double a=6.283185307179586*i/n; p.pts.push_back({d.cx+d.radius*cos(a),d.cy+d.radius*sin(a)}); }
        paths.push_back(p);
    }
    void addArc(const DL_ArcData& d) override {
        Path p;
        double a1=d.angle1*0.017453292519943295, a2=d.angle2*0.017453292519943295;
        while(a2<a1) a2+=6.283185307179586;
        int n=std::max(8,(int)std::ceil((a2-a1)*24.0));
        for(int i=0;i<=n;i++){ double a=a1+(a2-a1)*i/n; p.pts.push_back({d.cx+d.radius*cos(a),d.cy+d.radius*sin(a)}); }
        paths.push_back(p);
    }
    std::string json() {
        flushPoly();
        std::ostringstream o; o<<std::setprecision(15)<<"{\\"ok\\":true,\\"paths\\":[";
        for(size_t i=0;i<paths.size();++i){ if(i)o<<","; o<<"{\\"closed\\":"<<(paths[i].closed?"true":"false")<<",\\"points\\":[";
            for(size_t j=0;j<paths[i].pts.size();++j){if(j)o<<",";o<<"["<<paths[i].pts[j].first<<","<<paths[i].pts[j].second<<"]";}
            o<<"]}";
        }
        o<<"],\\"pathCount\\":"<<paths.size()<<"}"; return o.str();
    }
};
extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_DxflibNative_parseFile(JNIEnv* env, jobject, jstring path) {
    const char* p=env->GetStringUTFChars(path,nullptr);
    std::ifstream input(p,std::ios::in|std::ios::binary);
    env->ReleaseStringUTFChars(path,p);
    if(!input) return env->NewStringUTF("{\\"ok\\":false,\\"error\\":\\"cannot_open_input\\"}");
    DL_Dxf parser; Geometry g; bool ok=parser.in(input,&g);
    if(!ok) return env->NewStringUTF("{\\"ok\\":false,\\"error\\":\\"parse_failed\\"}");
    const std::string out=g.json();
    return env->NewStringUTF(out.c_str());
}
