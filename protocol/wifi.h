// Wi-Fi: commands HarmonyOS' Wi-Fi HAL / wpa (drivers/wifi/) send to Android (native/screen.cc -> Net.java) over MSHDISP after a D_WIFI header.
#pragma once
#include "disp.h"
enum { WIFI_MAX_APS=64 };
enum { WIFI_OP_SCAN=1, WIFI_OP_CONNECT=2, WIFI_OP_DISCONNECT=3, WIFI_OP_FORGET=4 };
struct WifiCmd { u32 op; int sec; char ssid[33]; char bssid[18]; char psk[65]; };
static_assert(sizeof(WifiCmd)==124);
