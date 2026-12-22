#include <Arduino.h>
#include <BLEDevice.h>
#include <BLE2902.h>
#include <BLEServer.h>
#include <atomic>
#include "ota.h"
#include <Preferences.h>

namespace {
constexpr char serviceId[] = "7431aa00-4d21-4db4-b100-000000000001";
constexpr char telemetryId[] = "7431aa00-4d21-4db4-b100-000000000002";
constexpr uint8_t inputPin = 0;
BLECharacteristic *telemetry;
std::atomic<bool> restartAdvertising{false};
std::atomic<bool> connected{false};
BenchOta ota;

class Callbacks : public BLEServerCallbacks {
    void onConnect(BLEServer *) override { connected = true; }
    void onDisconnect(BLEServer *) override { ota.disconnect(); connected = false; restartAdvertising = true; }
};
struct MapSettings {
    uint8_t format = 1, real = 0;
    uint16_t supply = 5000, ratio = 2000;
    int16_t offset = 0;
    uint16_t atmosphere = 1013, filter = 150;
    bool valid() const {
        return format == 1 && real <= 1 && supply >= 4750 && supply <= 5250 &&
            ratio >= 1000 && ratio <= 4000 && offset >= -500 && offset <= 500 &&
            atmosphere >= 700 && atmosphere <= 1100 && filter <= 2000;
    }
};
static_assert(sizeof(MapSettings) == 12, "settings format");
class MapStore : public BLECharacteristicCallbacks {
    Preferences prefs;
    MapSettings active;
    bool ready = false;
public:
    void begin() {
        ready = prefs.begin("basboost", false);
        MapSettings saved;
        if (ready && prefs.getBytesLength("map") == sizeof(saved) &&
            prefs.getBytes("map", &saved, sizeof(saved)) == sizeof(saved) && saved.valid()) active = saved;
    }
    void onRead(BLECharacteristic *c) override {
        c->setValue(reinterpret_cast<uint8_t*>(&active), sizeof(active));
    }
    void onWrite(BLECharacteristic *c) override {
        auto data = c->getValue();
        MapSettings next;
        if (!ready || data.size() != sizeof(next)) return;
        memcpy(&next, data.data(), sizeof(next));
        if (next.valid() && memcmp(&active, &next, sizeof(next)) &&
            prefs.putBytes("map", &next, sizeof(next)) == sizeof(next)) active = next;
    }
} mapStore;
Callbacks callbacks;

// ESP32-C3 is little endian. Only millivolts and raw are measurements.
struct Frame {
    int16_t demoPressure;
    uint16_t demoDuty, millivolts;
    uint16_t demoTarget, raw;
};
static_assert(sizeof(Frame) == 10, "BLE frame size");
}

void setup() {
    Serial.begin(115200);
    pinMode(9, INPUT_PULLUP);
    mapStore.begin();
    ota.begin();
    analogReadResolution(12);
    analogSetPinAttenuation(inputPin, ADC_11db);
    BLEDevice::init("BasBoost Bench");
    BLEDevice::setMTU(247);
    auto server = BLEDevice::createServer();
    server->setCallbacks(&callbacks);
    auto service = server->createService(serviceId);
    telemetry = service->createCharacteristic(telemetryId, BLECharacteristic::PROPERTY_NOTIFY);
    telemetry->addDescriptor(new BLE2902());
    auto update = service->createCharacteristic("7431aa00-4d21-4db4-b100-000000000003",
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_READ);
    update->setCallbacks(&ota);
    auto config = service->createCharacteristic("7431aa00-4d21-4db4-b100-000000000004",
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_READ);
    config->setCallbacks(&mapStore);
    ota.attachFast(service->createCharacteristic("7431aa00-4d21-4db4-b100-000000000005",
        BLECharacteristic::PROPERTY_WRITE_NR | BLECharacteristic::PROPERTY_READ));
    service->start();
    auto advertising = BLEDevice::getAdvertising();
    advertising->addServiceUUID(serviceId);
    advertising->setScanResponse(true);
    advertising->start();
}

void loop() {
    bool disconnected = restartAdvertising.exchange(false);
    ota.tick();
    if (disconnected) BLEDevice::startAdvertising();
    if (ota.paused()) { delay(25); return; }
    if (!connected) {
        static uint32_t idleLog = 0;
        if (Serial && millis() - idleLog >= 1500) {
            idleLog = millis();
            Serial.printf("BasBoost %s CPU=%u MHz OTA=%s heap=%u BLE idle\n", BASBOOST_RELEASE,
                getCpuFrequencyMhz(), ota.ready() ? "ready" : "error", ESP.getFreeHeap());
        }
        delay(200); return;
    }
    const uint32_t t = millis() % 12000;
    const int load = t < 2000 ? 0 : t < 5000 ? (t - 2000) / 30 :
                     t < 8000 ? 100 : t < 9000 ? (9000 - t) / 10 : 0;
    Frame frame{};
    frame.demoPressure = -56 + load * 106 / 100;
    frame.demoTarget = 50;
    frame.raw = analogRead(inputPin);
    frame.millivolts = analogReadMilliVolts(inputPin);
    telemetry->setValue(reinterpret_cast<uint8_t *>(&frame), sizeof(frame));
    telemetry->notify();
    static uint32_t lastPrint = 0;
    if (Serial && millis() - lastPrint >= 500) {
        lastPrint = millis();
        Serial.printf("BasBoost %s CPU=%u MHz OTA=%s GPIO0 ADC=%u mV=%u\n", BASBOOST_RELEASE,
            getCpuFrequencyMhz(), ota.ready() ? "ready" : "error", frame.raw, frame.millivolts);
    }
    delay(50);
}
