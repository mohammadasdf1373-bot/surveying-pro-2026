#include <dwg.h>
#include <dwg_api.h>
#include <array>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <string>
#include <sys/resource.h>
#include <sys/stat.h>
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
std::string esc(const std::string&s){std::string o;for(unsigned char c:s){switch(c){case '"':o+="\\\"";break;case '\\':o+="\\\\";break;case '\n':o+="\\n";break;case '\r':o+="\\r";break;case '\t':o+="\\t";break;default:if(c<32){char b[8];std::snprintf(b,sizeof b,"\\u%04x",c);o+=b;}else o+=char(c);}}return o;}
std::string version(const std::string&p){std::ifstream f(p,std::ios::binary);char b[6]={};f.read(b,6);if(f.gcount()!=6)return "invalid_or_truncated";std::string s(b,6);const char* labels[]={"AC1012 (R13)","AC1014 (R14)","AC1015 (R2000)","AC1018 (R2004)","AC1021 (R2007)","AC1024 (R2010)","AC1027 (R2013)","AC1032 (R2018 family)"};const char* sigs[]={"AC1012","AC1014","AC1015","AC1018","AC1021","AC1024","AC1027","AC1032"};for(int i=0;i<8;i++)if(s==sigs[i])return labels[i];return s+(s.rfind("AC10",0)==0?" (unknown AC10xx)":" (unrecognized)");}
double peak(){struct rusage u{};if(getrusage(RUSAGE_SELF,&u))return -1;
#if defined(__APPLE__)
return double(u.ru_maxrss)/(1024.0*1024.0);
#else
return double(u.ru_maxrss)/1024.0;
#endif
}
void printErrors(unsigned int code){std::cout<<"[";bool first=true;for(const auto&e:errors){unsigned int bit=static_cast<unsigned int>(e.flag);if(!(code&bit))continue;if(!first)std::cout<<",";first=false;std::cout<<"{\"symbol\":\""<<e.name<<"\",\"bit\":"<<bit<<",\"meaning\":\""<<esc(e.meaning)<<"\"}";}std::cout<<"]";}
}
int main(int argc,char**argv){
 if(argc!=2){std::cerr<<"Usage: dwg-probe <file.dwg>\n";return 64;}
 std::string p=argv[1];struct stat st{};if(stat(p.c_str(),&st)||!S_ISREG(st.st_mode)){std::cerr<<"Not a regular readable file: "<<p<<"\n";return 66;}
 Dwg_Data d{};auto t0=std::chrono::steady_clock::now();int err=dwg_read_file(p.c_str(),&d);auto t1=std::chrono::steady_clock::now();
 long long ms=std::chrono::duration_cast<std::chrono::milliseconds>(t1-t0).count();bool ok=err<DWG_ERR_CRITICAL;
 unsigned long long entities=ok?d.num_entities:0,layers=0;
 if(ok&&d.object)for(BITCODE_BL i=0;i<d.num_objects;i++)if(d.object[i].fixedtype==DWG_TYPE_LAYER)++layers;
 double mem=peak();
 std::cout<<std::setprecision(3)<<"{\"path\":\""<<esc(p)<<"\",\"size_bytes\":"<<static_cast<unsigned long long>(st.st_size)
 <<",\"detected_version\":\""<<esc(version(p))<<"\",\"parse_result\":\""<<(ok?"ok":"fail")
 <<"\",\"error_code\":"<<static_cast<unsigned int>(err)<<",\"error_bits_decoded\":";
 printErrors(static_cast<unsigned int>(err));
 std::cout<<",\"entity_count\":";if(ok)std::cout<<entities;else std::cout<<"null";
 std::cout<<",\"layer_count\":";if(ok)std::cout<<layers;else std::cout<<"null";
 std::cout<<",\"parse_time_ms\":"<<ms<<",\"peak_memory_mb\":";
 if(mem<0)std::cout<<"null";else std::cout<<mem;std::cout<<"}\n";
 dwg_free(&d);return ok?0:2;
}
