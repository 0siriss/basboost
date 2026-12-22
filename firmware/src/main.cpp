#include <Arduino.h>
#include <BLEDevice.h>
#include <BLE2902.h>
#include <BLEServer.h>
#include <atomic>
#include "ota.h"
#include <Preferences.h>
#include <driver/temp_sensor.h>

namespace {
constexpr char serviceId[] = "7431aa00-4d21-4db4-b100-000000000001";
constexpr char telemetryId[] = "7431aa00-4d21-4db4-b100-000000000002";
constexpr uint8_t inputPin = 0;
BLECharacteristic *telemetry;
std::atomic<bool> restartAdvertising{false};
std::atomic<bool> connected{false};
BenchOta ota;
void stopService();
void linkLost();
void invalidateMap();

class Callbacks : public BLEServerCallbacks {
    void onConnect(BLEServer *) override { connected = true; }
    void onDisconnect(BLEServer *) override { connected = false; linkLost(); ota.disconnect(); restartAdvertising = true; }
};
struct MapSettings {
    uint8_t format = 1, real = 1;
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
    portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;
    bool ready = false;
    bool stored = false;
    bool writeFailed = false;
public:
    void begin() {
        ready = prefs.begin("basboost", false);
        MapSettings saved;
        if (ready && prefs.getBytesLength("map") == sizeof(saved) &&
            prefs.getBytes("map", &saved, sizeof(saved)) == sizeof(saved) && saved.valid()) {
            active = saved;
            stored = saved.real == 1;
        }
        active.real = 1;
    }
    MapSettings snapshot() {
        portENTER_CRITICAL(&mux);
        auto copy = active;
        portEXIT_CRITICAL(&mux);
        return copy;
    }
    void onRead(BLECharacteristic *c) override {
        if (writeFailed) {
            writeFailed = false;
            uint8_t invalid = 0;
            c->setValue(&invalid, 1);
            return;
        }
        c->setValue(reinterpret_cast<uint8_t*>(&active), sizeof(active));
    }
    void onWrite(BLECharacteristic *c) override {
        writeFailed = true;
        auto data = c->getValue();
        MapSettings next;
        if (!ready || data.size() != sizeof(next)) return;
        memcpy(&next, data.data(), sizeof(next));
        next.real = 1;
        stopService();
        invalidateMap();
        if (!next.valid()) return;
        if (!stored || memcmp(&active, &next, sizeof(next))) {
            MapSettings verified;
            if (prefs.putBytes("map", &next, sizeof(next)) != sizeof(next) ||
                prefs.getBytes("map", &verified, sizeof(verified)) != sizeof(verified) ||
                memcmp(&next, &verified, sizeof(next))) return;
            portENTER_CRITICAL(&mux);
            active = next;
            stored = true;
            portEXIT_CRITICAL(&mux);
        }
        writeFailed = false;
    }
} mapStore;
Callbacks callbacks;

// First 10 bytes retain the original layout. INT16_MIN means no reading.
struct Frame {
    int16_t pressure;
    uint16_t duty, millivolts;
    uint16_t target, raw;
    int16_t dieDeciC;
    uint8_t mode, calculated, reason, sequence, protocol, reserved;
};
static_assert(sizeof(Frame) == 18, "BLE frame size");
#include "service.h"
void invalidateMap() { serviceControl.invalidateMap(); }

class ControlStore : public BLECharacteristicCallbacks {
    Preferences prefs;
    ControlSettings active;
    bool ready = false, failed = false;
public:
    void begin() {
        ready = prefs.begin("basboost", false);
        ControlSettings saved;
        const bool persisted = ready && prefs.getBytesLength("control") == sizeof(saved) &&
            prefs.getBytes("control", &saved, sizeof(saved)) == sizeof(saved) && saved.valid();
        if (persisted) active = saved;
        serviceControl.configure(active, persisted);
    }
    void onRead(BLECharacteristic *c) override {
        if (failed || !ready) {
            uint8_t error = 0;
            c->setValue(&error, 1);
            failed = false;
        } else c->setValue(reinterpret_cast<uint8_t*>(&active), sizeof(active));
    }
    void onWrite(BLECharacteristic *c) override {
        failed = true;
        ControlSettings next, verified;
        if (!ready || ota.updating() || c->getLength() != sizeof(next)) return;
        memcpy(&next, c->getData(), sizeof(next));
        if (!next.valid()) return;
        stopService();
        if (prefs.putBytes("control", &next, sizeof(next)) != sizeof(next) ||
            prefs.getBytes("control", &verified, sizeof(verified)) != sizeof(verified) ||
            memcmp(&next, &verified, sizeof(next))) return;
        active = verified;
        serviceControl.configure(active, true);
        failed = false;
    }
} controlStore;

int16_t dieTemperature() {
    static int16_t cached = INT16_MIN;
    static uint32_t last = 0;
    static bool started = false;
    if (started && millis() - last < 2000) return cached;
    started = true;
    last = millis();
    cached = INT16_MIN;
    temp_sensor_config_t config = TSENS_CONFIG_DEFAULT();
    float c = 0;
    if (temp_sensor_set_config(config) != ESP_OK || temp_sensor_start() != ESP_OK) return cached;
    auto rc = temp_sensor_read_celsius(&c);
    temp_sensor_stop();
    if (rc == ESP_OK && c >= -10 && c <= 80) cached = lroundf(c * 10);
    else {
        // A hot die can exceed the default sensor range.
        config.dac_offset = TSENS_DAC_L0;
        if (temp_sensor_set_config(config) == ESP_OK && temp_sensor_start() == ESP_OK) {
            rc = temp_sensor_read_celsius(&c);
            temp_sensor_stop();
            if (rc == ESP_OK && c >= 50 && c <= 125) cached = lroundf(c * 10);
        }
    }
    return cached;
}
}

void setup() {
    Serial.begin(115200);
    pinMode(9, INPUT_PULLUP);
    serviceControl.begin();
    controlStore.begin();
    ota.beforeStart = stopService;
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
    service->createCharacteristic("7431aa00-4d21-4db4-b100-000000000006",
        BLECharacteristic::PROPERTY_WRITE)->setCallbacks(&serviceControl);
    service->createCharacteristic("7431aa00-4d21-4db4-b100-000000000007",
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_READ)->setCallbacks(&controlStore);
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
    Frame frame{};
    frame.protocol = 3;
    frame.raw = analogRead(inputPin);
    frame.millivolts = analogReadMilliVolts(inputPin);
    serviceControl.sample(frame, mapStore.snapshot());
    if (!connected) {
        static uint32_t idleLog = 0;
        if (Serial && millis() - idleLog >= 1500) {
            idleLog = millis();
            Serial.printf("BasBoost %s BLE idle MAP=%d target=%u calculated=%u output=%u\n", BASBOOST_RELEASE,
                frame.pressure, frame.target, frame.calculated, frame.duty);
        }
        delay(50); return;
    }
    frame.dieDeciC = dieTemperature();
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
