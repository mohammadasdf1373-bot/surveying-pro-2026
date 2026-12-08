#include <dwg.h>
#include <dwg_api.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <string>
#include <thread>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>
#if defined(__APPLE__)
#include <mach/mach.h>
#endif
namespace {
enum class ErrorFlag : unsigned int {
 WrongCrc=DWG_ERR_WRONGCRC, NotYetSupported=DWG_ERR_NOTYETSUPPORTED,
 UnhandledClass=DWG_ERR_UNHANDLEDCLASS, InvalidType=DWG_ERR_INVALIDTYPE,
 InvalidHandle=DWG_ERR_INVALIDHANDLE, InvalidEed=DWG_ERR_INVALIDEED,
 ValueOutOfBounds=DWG_ERR_VALUEOUTOFBOUNDS, ClassesNotFound=DWG_ERR_CLASSESNOTFOUND,
 SectionNotFound=DWG_ERR_SECTIONNOTFOUND, PageNotFound=DWG_ERR_PAGENOTFOUND,
 InternalError=DWG_ERR_INTERNALERROR, InvalidDwg=DWG_ERR_INVALIDDWG,
 IoError=DWG_ERR_IOERROR, OutOfMemory=DWG_ERR_OUTOFMEM
};
struct ErrorInfo { ErrorFlag flag; const char* name; const char* meaning; };
constexpr std::array<ErrorInfo,14> errors{{
 {ErrorFlag::WrongCrc,"DWG_ERR_WRONGCRC","CRC/checksum mismatch"},
 {ErrorFlag::NotYetSupported,"DWG_ERR_NOTYETSUPPORTED","Feature not yet supported"},
 {ErrorFlag::UnhandledClass,"DWG_ERR_UNHANDLEDCLASS","DWG class not handled"},
 {ErrorFlag::InvalidType,"DWG_ERR_INVALIDTYPE","Invalid object/entity type"},
 {ErrorFlag::InvalidHandle,"DWG_ERR_INVALIDHANDLE","Invalid or unresolved handle"},
 {ErrorFlag::InvalidEed,"DWG_ERR_INVALIDEED","Invalid extended entity data"},
 {ErrorFlag::ValueOutOfBounds,"DWG_ERR_VALUEOUTOFBOUNDS","Value outside permitted bounds"},
 {ErrorFlag::ClassesNotFound,"DWG_ERR_CLASSESNOTFOUND","Critical: class section/data not found"},
 {ErrorFlag::SectionNotFound,"DWG_ERR_SECTIONNOTFOUND","Critical: required section not found"},
 {ErrorFlag::PageNotFound,"DWG_ERR_PAGENOTFOUND","Critical: page not found"},
 {ErrorFlag::InternalError,"DWG_ERR_INTERNALERROR","Critical: internal parser error"},
 {ErrorFlag::InvalidDwg,"DWG_ERR_INVALIDDWG","Critical: invalid/corrupt DWG"},
 {ErrorFlag::IoError,"DWG_ERR_IOERROR","Critical: file I/O error"},
 {ErrorFlag::OutOfMemory,"DWG_ERR_OUTOFMEM","Critical: allocation failed"}
}};
std::atomic<bool> finished{false};
std::atomic<double> peak_mb{0.0};
std::string json_escape(const std::string& s) {
 std::string o;
 for(unsigned char c:s) switch(c) {
 case '"':o+="\\\"";break; case '\\':o+="\\\\";break;
 case '\n':o+="\\n";break;case '\r':o+="\\r";break;case '\t':o+="\\t";break;
 default:if(c<32){char b[8];std::snprintf(b,sizeof b,"\\u%04x",c);o+=b;}else o+=char(c);
 }
 return o;
}
std::string detected_version(const std::string& p) {
 std::ifstream f(p,std::ios::binary);char b[6]={};f.read(b,6);
 if(f.gcount()!=6)return "invalid_or_truncated";
 std::string s(b,6);
 const char* sigs[]={"AC1012","AC1014","AC1015","AC1018","AC1021","AC1024","AC1027","AC1032"};
 const char* labels[]={"AC1012 (R13)","AC1014 (R14)","AC1015 (R2000)","AC1018 (R2004)","AC1021 (R2007)","AC1024 (R2010)","AC1027 (R2013)","AC1032 (R2018 family)"};
 for(int i=0;i<8;i++)if(s==sigs[i])return labels[i];
 return s+(s.rfind("AC10",0)==0?" (unknown AC10xx)":" (unrecognized)");
}
double current_rss_mb() {
#if defined(__linux__)
 std::ifstream f("/proc/self/statm"); long total=0,resident=0;
 if(!(f>>total>>resident))return -1;
 return double(resident)*double(sysconf(_SC_PAGESIZE))/(1024.0*1024.0);
#elif defined(__APPLE__)
 mach_task_basic_info_data_t info{}; mach_msg_type_number_t count=MACH_TASK_BASIC_INFO_COUNT;
 if(task_info(mach_task_self(),MACH_TASK_BASIC_INFO,reinterpret_cast<task_info_t>(&info),&count)!=KERN_SUCCESS)return -1;
 return double(info.resident_size)/(1024.0*1024.0);
#else
 return -1;
#endif
}
double peak_rss_mb() {
 struct rusage u{};if(getrusage(RUSAGE_SELF,&u))return peak_mb.load();
#if defined(__APPLE__)
 double v=double(u.ru_maxrss)/(1024.0*1024.0);
#else
 double v=double(u.ru_maxrss)/1024.0;
#endif
 return std::max(v,peak_mb.load());
}
void update_peak(double v) {
 if(v<0)return;double old=peak_mb.load();
 while(v>old&&!peak_mb.compare_exchange_weak(old,v)){}
}
void write_json(const std::string& out,const std::string& p,long long size,const std::string& ver,
 const std::string& status,int code,long long ms,double mem,unsigned long long entities,
 unsigned long long layers,bool counts) {
 std::ostringstream s;s<<std::setprecision(3)
 <<"{\"path\":\""<<json_escape(p)<<"\",\"size_bytes\":"<<size
 <<",\"detected_version\":\""<<json_escape(ver)<<"\",\"status\":\""<<status
 <<"\",\"parse_result\":\""<<(status=="ok"?"ok":"fail")<<"\",\"error_code\":";
 if(code<0)s<<"null";else s<<static_cast<unsigned int>(code);
 s<<",\"error_bits_decoded\":[";
 bool first=true;
 if(code>=0)for(const auto&e:errors){unsigned int bit=static_cast<unsigned int>(e.flag);if(!(static_cast<unsigned int>(code)&bit))continue;
  if(!first)s<<",";first=false;s<<"{\"symbol\":\""<<e.name<<"\",\"bit\":"<<bit<<",\"meaning\":\""<<json_escape(e.meaning)<<"\"}";
 }
 s<<"],\"entity_count\":";if(counts)s<<entities;else s<<"null";
 s<<",\"layer_count\":";if(counts)s<<layers;else s<<"null";
 s<<",\"parse_time_ms\":";if(ms<0)s<<"null";else s<<ms;
 s<<",\"peak_memory_mb\":";if(mem<0)s<<"null";else s<<mem;s<<"}\n";
 std::string data=s.str();
 if(out.empty())std::cout<<data<<std::flush;
 else {std::ofstream f(out,std::ios::binary|std::ios::trunc);f<<data;f.flush();}
}
}
int main(int argc,char**argv) {
 std::string path,out;double max_memory_mb=0;
 for(int i=1;i<argc;i++) {
  std::string a=argv[i];
  if(a=="--json-out"&&i+1<argc)out=argv[++i];
  else if(a=="--max-memory-mb"&&i+1<argc){char*e=nullptr;max_memory_mb=std::strtod(argv[++i],&e);if(!e||*e||max_memory_mb<=0){std::cerr<<"Invalid --max-memory-mb\n";return 64;}}
  else if(a=="--help"){std::cout<<"Usage: dwg-probe [--max-memory-mb N] [--json-out FILE] <file.dwg>\n";return 0;}
  else if(!a.empty()&&a[0]=='-'){std::cerr<<"Unknown option: "<<a<<"\n";return 64;}
  else if(path.empty())path=a;else {std::cerr<<"Only one input file is accepted\n";return 64;}
 }
 if(path.empty()){std::cerr<<"Usage: dwg-probe [--max-memory-mb N] [--json-out FILE] <file.dwg>\n";return 64;}
 struct stat st{};if(stat(path.c_str(),&st)||!S_ISREG(st.st_mode)){std::cerr<<"Not a regular readable file: "<<path<<"\n";return 66;}
 const long long size=static_cast<long long>(st.st_size);const std::string ver=detected_version(path);
 auto start=std::chrono::steady_clock::now();
 std::thread watchdog;
 if(max_memory_mb>0) {
  watchdog=std::thread([&,max_memory_mb]{
   while(!finished.load()) {
    double rss=current_rss_mb();update_peak(rss);
    if(rss>=max_memory_mb) {
     auto now=std::chrono::steady_clock::now();
     long long ms=std::chrono::duration_cast<std::chrono::milliseconds>(now-start).count();
     write_json(out,path,size,ver,"oom_guard",-1,ms,peak_rss_mb(),0,0,false);
     std::_Exit(75);
    }
    std::this_thread::sleep_for(std::chrono::seconds(1));
   }
  });
 }
 Dwg_Data data{};int err=dwg_read_file(path.c_str(),&data);
 auto end=std::chrono::steady_clock::now();finished.store(true);
 if(watchdog.joinable())watchdog.join();
 long long ms=std::chrono::duration_cast<std::chrono::milliseconds>(end-start).count();
 bool ok=err<DWG_ERR_CRITICAL;unsigned long long entities=ok?data.num_entities:0,layers=0;
 if(ok&&data.object)for(BITCODE_BL i=0;i<data.num_objects;i++)if(data.object[i].fixedtype==DWG_TYPE_LAYER)++layers;
 update_peak(current_rss_mb());double mem=peak_rss_mb();
 write_json(out,path,size,ver,ok?"ok":"fail",static_cast<int>(err),ms,mem,entities,layers,ok);
 dwg_free(&data);return ok?0:2;
}
