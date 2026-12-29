// What the app writes about Android's Wi-Fi connection (/dev/msh/wifi) and scan list (/dev/msh/wifi_scan), plus D_WIFI commands back to Android.
#pragma once
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <fcntl.h>
#include <unistd.h>
#include <pthread.h>
#include <time.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include "wifi.h"
extern "C" int HiLogPrint(int type,int level,unsigned domain,const char*tag,const char*fmt,...);
#define LOG(...) HiLogPrint(3,4,0xD001566,"msh.wifi",__VA_ARGS__)
struct Air{ char ssid[33]; uint8_t bssid[6]; int rssi,freq,speed,sec,std; bool on; };
static inline bool parse_bssid(const char*v,uint8_t out[6]){
  unsigned m[6]; if(sscanf(v,"%x:%x:%x:%x:%x:%x",m,m+1,m+2,m+3,m+4,m+5)!=6)return false;
  for(int i=0;i<6;i++)out[i]=(uint8_t)m[i]; return true;
}
static inline Air air(){ Air a={}; char b[600]; int f=open("/dev/msh/wifi",O_RDONLY|O_CLOEXEC); if(f<0)return a; long n=read(f,b,sizeof b-1); close(f); if(n<=0)return a; b[n]=0;
  for(char*l=b;*l;){ char*e=strchr(l,'\n'); if(e)*e=0; char*v=strchr(l,'='); if(v){ *v++=0; if(!strcmp(l,"ssid"))strncpy(a.ssid,v,32); else if(!strcmp(l,"rssi"))a.rssi=atoi(v); else if(!strcmp(l,"freq"))a.freq=atoi(v); else if(!strcmp(l,"speed"))a.speed=atoi(v); else if(!strcmp(l,"security"))a.sec=atoi(v); else if(!strcmp(l,"standard"))a.std=atoi(v); else if(!strcmp(l,"bssid"))parse_bssid(v,a.bssid); } if(!e)break; l=e+1; }
  a.on=a.ssid[0]&&a.freq>0; if(a.rssi>=0||a.rssi<-120)a.rssi=-60; return a; }
static inline int air_scan(Air*out,int cap){
  if(!out||cap<=0)return 0;
  int n=0;
  if(FILE*f=fopen("/dev/msh/wifi_scan","re")){
    char line[256];
    while(n<cap&&fgets(line,sizeof line,f)){
      size_t len=strlen(line); while(len&&(line[len-1]=='\n'||line[len-1]=='\r'))line[--len]=0;
      char*p1=strchr(line,'\t'); if(!p1)continue; *p1++=0;
      char*p2=strchr(p1,'\t'); if(!p2)continue; *p2++=0;
      char*p3=strchr(p2,'\t'); if(!p3)continue; *p3++=0;
      char*p4=strchr(p3,'\t'); if(!p4)continue; *p4++=0;
      char*p5=strchr(p4,'\t'); if(!p5)continue; *p5++=0;
      Air a={};
      if(!parse_bssid(line,a.bssid))continue;
      a.freq=atoi(p1); a.rssi=atoi(p2); a.sec=atoi(p3); a.std=atoi(p4);
      strncpy(a.ssid,p5,32); a.ssid[32]=0;
      if(!a.ssid[0]||a.freq<=0)continue;
      if(a.rssi>=0||a.rssi<-120)a.rssi=-60;
      a.on=true;
      out[n++]=a;
    }
    fclose(f);
  }
  Air cur=air();
  if(cur.on){
    bool seen=false;
    for(int i=0;i<n;i++)if(!memcmp(out[i].bssid,cur.bssid,6)&&!strcmp(out[i].ssid,cur.ssid)){ out[i]=cur; seen=true; break; }
    if(!seen){
      if(n<cap){ memmove(out+1,out,(size_t)n*sizeof(Air)); out[0]=cur; n++; }
      else out[0]=cur;
    }
  }
  return n;
}
static inline bool wifi_send_cmd(u32 op,int sec,const char*ssid,const char*bssid,const char*psk){
  int s=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0);
  if(s<0)return false;
  sockaddr_un u; memset(&u,0,sizeof u);
  u.sun_family=AF_UNIX; strcpy(u.sun_path,MSHDISP);
  int cr; do cr=connect(s,(sockaddr*)&u,offsetof(sockaddr_un,sun_path)+strlen(MSHDISP)+1); while(cr<0&&errno==EINTR);
  if(cr){ close(s); return false; }
  DMsg m; memset(&m,0,D_HEAD); m.type=D_WIFI;
  ssize_t sr; do sr=send(s,&m,D_HEAD,MSG_NOSIGNAL); while(sr<0&&errno==EINTR);
  if(sr!=(ssize_t)D_HEAD){ close(s); return false; }
  WifiCmd q; memset(&q,0,sizeof q);
  q.op=op; q.sec=sec;
  if(ssid)strncpy(q.ssid,ssid,sizeof q.ssid-1);
  if(bssid)strncpy(q.bssid,bssid,sizeof q.bssid-1);
  if(psk)strncpy(q.psk,psk,sizeof q.psk-1);
  do sr=send(s,&q,sizeof q,MSG_NOSIGNAL); while(sr<0&&errno==EINTR);
  close(s);
  return sr==(ssize_t)sizeof q;
}
