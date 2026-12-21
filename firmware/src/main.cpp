#include <Arduino.h>
#include <BLEDevice.h>
#include <BLE2902.h>
#include <BLEServer.h>
#include <atomic>
#include "ota.h"

namespace {
constexpr char serviceId[] = "7431aa00-4d21-4db4-b100-000000000001";
constexpr char telemetryId[] = "7431aa00-4d21-4db4-b100-000000000002";
constexpr uint8_t inputPin = 0;
BLECharacteristic *telemetry;
std::atomic<bool> restartAdvertising{false};

class Callbacks : public BLEServerCallbacks {
    void onDisconnect(BLEServer *) override { restartAdvertising = true; }
};
Callbacks callbacks;
BenchOta ota;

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
    service->start();
    auto advertising = BLEDevice::getAdvertising();
    advertising->addServiceUUID(serviceId);
    advertising->setScanResponse(true);
    advertising->start();
}

void loop() {
    bool disconnected = restartAdvertising.exchange(false);
    ota.tick(disconnected);
    if (disconnected) BLEDevice::startAdvertising();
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
        Serial.printf("BasBoost GPIO0 ADC=%u mV=%u\n", frame.raw, frame.millivolts);
    }
    delay(50);
}
