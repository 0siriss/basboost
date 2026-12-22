// Host test of production service state transitions, without energizing any pin.
using uint8_t = unsigned char;
using uint32_t = unsigned int;
using SemaphoreHandle_t = int*;
constexpr int LOW=0, OUTPUT=1, portMAX_DELAY=0, pdPASS=1;
static uint32_t now;
static bool connected=true, held=false, updating=false;
static int pwm;
struct { bool updating() { return ::updating; } } ota;
uint32_t millis(){return now;}
int digitalRead(int){return !held;}
void digitalWrite(int,int){}
void pinMode(int,int){}
void ledcWrite(int,int v){pwm=v;}
void ledcDetachPin(int){}
void ledcAttachPin(int,int){}
int ledcSetup(int,int hz,int){return hz;}
int* xSemaphoreCreateMutex(){static int mutex;return &mutex;}
void xSemaphoreTake(bool,int){}
void xSemaphoreGive(bool){}
int xTaskCreate(void (*)(void*), const char*, int, void*,int,void*){return 1;}
int pdMS_TO_TICKS(int v){return v;}
void vTaskDelay(int){}
int lroundf(float x){return int(x+(x<0?-.5f:.5f));}
float constrain(float x,float low,float high){return x<low?low:x>high?high:x;}
struct BLECharacteristic {
    uint8_t p[4];
    uint8_t *getData(){return p;}
    int getLength(){return 4;}
};
struct BLECharacteristicCallbacks {
    virtual void onWrite(BLECharacteristic*){}
};
struct Frame { int millivolts,raw,pressure,mode,duty,reason,sequence,target,calculated; };
struct MapSettings { int supply=5000,ratio=2000,offset=0,atmosphere=1013,filter=150; };
#include "../src/service.h"

extern "C" int test() {
    auto &s=serviceControl;
    s.begin();
    BLECharacteristic start{{1,25,10,1}}, preview{{2,100,0,2}}, stop{{0,0,0,3}};
    auto tick=[&](uint32_t ms){now+=ms; s.checkInterlockForTest();};
    auto rearm=[&](){held=false;tick(110); held=true;s.onWrite(&start);};
    tick(110);s.onWrite(&start);if(pwm) return 1;
    rearm();if(!pwm) return 2;
    tick(1999);if(!pwm) return 3;
    tick(1);if(pwm) return 4;
    s.onWrite(&start);if(pwm) return 5;
    rearm();held=false;tick(10);if(pwm) return 6;
    rearm();s.onWrite(&stop);if(pwm) return 7;
    rearm();connected=false;tick(10);if(pwm) return 8;
    connected=true; rearm();updating=true;tick(10);if(pwm) return 9;
    updating=false; start.p[2]=41;rearm();if(pwm) return 10;
    s.onWrite(&preview); Frame f{890,1500};MapSettings m;s.sample(f,m);
    if(f.mode!=2 || f.calculated<=0 || f.duty || pwm) return 11;
    f={};s.sample(f,m);if(f.mode || f.reason!=4 || pwm) return 12;
    return 0;
}
