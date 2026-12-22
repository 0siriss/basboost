// Host test of production service state transitions, without energizing any pin.
using uint8_t = unsigned char;
using uint32_t = unsigned int;
using SemaphoreHandle_t = int*;
constexpr int LOW=0, OUTPUT=1, INPUT_PULLUP=2, portMAX_DELAY=0, pdPASS=1;
static uint32_t now;
static bool connected=true, held=false, updating=false;
static int pwm;
struct { bool updating() { return ::updating; } } ota;
uint32_t millis(){return now;}
static bool closed=false;
int digitalRead(int pin){return pin==5 ? !closed : !held;}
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
    uint8_t p[5];
    int size=4;
    uint8_t *getData(){return p;}
    int getLength(){return size;}
};
struct BLECharacteristicCallbacks {
    virtual void onWrite(BLECharacteristic*){}
};
struct Frame { int millivolts,raw,pressure,mode,duty,reason,sequence,target,calculated,reserved; };
struct MapSettings { int supply=5000,ratio=2000,offset=0,atmosphere=1013,filter=150; };
#include "../src/service.h"

extern "C" int test() {
    auto &s=serviceControl;
    s.begin();
    BLECharacteristic start{{1,25,10,1}}, preview{{2,100,0,2}}, stop{{0,0,0,3}};
    auto tick=[&](uint32_t ms){now+=ms; s.checkInterlockForTest();};
    Frame f{}; MapSettings m;
    auto sample=[&](int mv, int raw=1500){f={mv,raw};s.sample(f,m);};
    auto rearm=[&](){held=false;tick(110); sample(890); held=true;s.onWrite(&start);};
    tick(110);s.onWrite(&start);if(pwm) return 1;
    rearm();if(!pwm) return 2;
    for(int i=0;i<19;++i){tick(100);sample(890);}
    tick(99);if(!pwm) return 3;
    tick(1);if(pwm) return 4;
    s.onWrite(&start);if(pwm) return 5;
    rearm();held=false;tick(10);if(pwm) return 6;
    rearm();s.onWrite(&stop);if(pwm) return 7;
    rearm();connected=false;tick(10);if(pwm) return 8;
    connected=true; rearm();updating=true;tick(10);if(pwm) return 9;
    updating=false; start.p[2]=41;rearm();if(pwm) return 10;
    s.onWrite(&preview);tick(150);sample(890);
    if(f.mode!=2 || f.calculated<=0 || f.duty || pwm) return 11;
    f={};s.sample(f,m);if(f.calculated || pwm) return 12;
    BLECharacteristic bench{{3,25,5,4,100},5};
    auto enable=[&](){held=false;tick(120);sample(890);held=true;s.onWrite(&bench);};
    auto measure=[&](int mv){tick(150);f={mv,1500};s.sample(f,m);};
    enable();measure(600);if(pwm || f.mode!=3) return 13;
    for(int i=0;i<12;i++) measure(890);
    if(!pwm || f.duty!=5 || f.calculated!=5) return 14;
    measure(1210);if(pwm || f.mode!=3) return 15;
    measure(1300);if(pwm || f.reason!=5) return 16;
    enable();measure(890);held=false;tick(10);if(pwm) return 17;
    enable();measure(890);tick(201);if(pwm) return 18;
    enable();measure(890);measure(0);if(pwm || f.reason!=4) return 19;
    enable();measure(890);measure(650);if(pwm || f.reason!=7) return 20;
    enable();for(int i=0;i<100;i++) measure(890);
    if(pwm || f.mode!=0 || f.reason!=2) return 21;
    enable();measure(890);updating=true;tick(10);if(pwm) return 22;
    updating=false;enable();measure(890);connected=false;tick(10);if(pwm) return 23;
    ControlSettings cfg;cfg.limit=7;cfg.goal=120;cfg.step=2;
    s.configure(cfg,true);held=false;closed=true;tick(500);measure(890);
    if(pwm || f.mode || f.target!=120 || f.calculated!=2) return 24;
    closed=false;tick(350);sample(890);closed=true;tick(120);sample(890);measure(890);
    if(f.mode!=4 || !pwm || f.duty!=2) return 25;
    linkLost();for(int i=0;i<8;i++) measure(890);
    if(f.mode!=4 || f.duty!=7 || !pwm) return 26;
    measure(1350);if(pwm || f.duty) return 27;
    closed=false;tick(10);measure(890);if(pwm || f.mode) return 28;
    closed=false;tick(350);sample(890);closed=true;tick(120);sample(890);measure(890);measure(0);
    if(pwm || f.mode || f.reason!=4 || f.reserved!=1) return 29;
    measure(890);if(pwm || f.mode || f.reserved) return 30;
    connected=true;closed=false;start.p[2]=10;
    rearm();if(!pwm) return 31;
    sample(50);if(pwm || f.reason!=4 || !f.reserved) return 32;
    sample(890);s.onWrite(&start);if(pwm) return 33;
    sample(2500,4095);if(!f.reserved) return 34;
    return 0;
}
