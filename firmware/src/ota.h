#pragma once
#include <atomic>
#include <esp_ota_ops.h>
#include <mbedtls/pk.h>
#include <mbedtls/sha256.h>
#include "public_key.h"
#include "version.h"

// Write 01 to start, 02 + bytes for manifest then image, 03 to commit.
// Read status: 0 idle, 1 receiving, 2 committed, 3 rejected, 4 BOOT required, 5 old version.
class BenchOta : public BLECharacteristicCallbacks {
    uint8_t header[108]{};
    size_t filled = 0, expected = 0, received = 0;
    uint8_t status = 0;
    uint32_t last = 0;
    esp_ota_handle_t handle = 0;
    const esp_partition_t *slot = nullptr;
    mbedtls_sha256_context hash{};
    // BLE callbacks are serialized by BTC_TASK. One outstanding command; the
    // worker exclusively owns the OTA handle, SHA state and session timeout.
    TaskHandle_t worker = nullptr;
    SemaphoreHandle_t done = nullptr;
    uint8_t packet[244];
    size_t packetSize = 0;
    std::atomic<uint8_t> result{0};
    std::atomic<uint32_t> accepted{0};
    std::atomic<bool> streaming{false};
    BLECharacteristic *fast = nullptr;
    bool fastPacket = false;
    std::atomic<bool> cancel{false}, stalled{false};
    std::atomic<uint32_t> rebootAt{0};

    void abortTransfer(uint8_t reason) {
        if (handle) esp_ota_abort(handle);
        handle = 0;
        mbedtls_sha256_free(&hash);
        filled = received = 0;
        streaming = false;
        status = reason;
    }

    bool verifyManifest() {
        uint32_t version;
        memcpy(&version, header + 4, 4);
        memcpy(&expected, header + 8, 4);
        slot = esp_ota_get_next_update_partition(nullptr);
        if (memcmp(header, "BBC3", 4) || !slot || !expected || expected > slot->size) return false;
        if (version <= BASBOOST_VERSION) { status = 5; return false; }
        uint8_t digest[32];
        mbedtls_pk_context pk;
        mbedtls_pk_init(&pk);
        mbedtls_mpi r, s;
        mbedtls_mpi_init(&r);
        mbedtls_mpi_init(&s);
        bool valid = mbedtls_sha256_ret(header, 44, digest, 0) == 0 &&
            mbedtls_pk_parse_public_key(&pk, (const uint8_t*)otaKey, sizeof(otaKey)) == 0 &&
            mbedtls_mpi_read_binary(&r, header + 44, 32) == 0 &&
            mbedtls_mpi_read_binary(&s, header + 76, 32) == 0;
        if (valid) {
            auto ec = mbedtls_pk_ec(pk);
            valid = mbedtls_ecdsa_verify(&ec->grp, digest, 32, &ec->Q, &r, &s) == 0;
        }
        mbedtls_mpi_free(&r);
        mbedtls_mpi_free(&s);
        mbedtls_pk_free(&pk);
        mbedtls_sha256_init(&hash);
        return valid && mbedtls_sha256_starts_ret(&hash, 0) == 0 &&
            esp_ota_begin(slot, OTA_WITH_SEQUENTIAL_WRITES, &handle) == ESP_OK;
    }

    void process(const uint8_t *p, size_t n) {
        if (!n || status == 2) return;
        last = millis();
        if (*p == 1 && n == 1) {
            abortTransfer(digitalRead(9) == LOW ? 1 : 4);
            return;
        }
        if (status != 1) return;
        if (*p == 2 && n > 1) {
            ++p; --n;
            if (filled < sizeof(header)) {
                size_t part = std::min(n, sizeof(header) - filled);
                memcpy(header + filled, p, part);
                filled += part; p += part; n -= part;
                if (filled == sizeof(header)) {
                    if (!verifyManifest()) return abortTransfer(status == 5 ? 5 : 3);
                    Serial.printf("OTA verified, stack free=%u heap=%u\n",
                        uxTaskGetStackHighWaterMark(nullptr), ESP.getFreeHeap());
                }
            }
            if (n && (received + n > expected || esp_ota_write(handle, p, n) != ESP_OK ||
                      mbedtls_sha256_update_ret(&hash, p, n))) return abortTransfer(3);
            received += n;
            return;
        }
        uint8_t digest[32];
        if (*p != 3 || n != 1 || !handle || received != expected ||
            mbedtls_sha256_finish_ret(&hash, digest) || memcmp(digest, header + 12, 32)) return abortTransfer(3);
        auto result = esp_ota_end(handle);
        handle = 0;
        if (result != ESP_OK || esp_ota_set_boot_partition(slot) != ESP_OK) return abortTransfer(3);
        status = 2;
        rebootAt = millis() + 5000;
    }

    // The first four bytes of a fast write are the absolute image offset.
    // Missing or duplicated frames never advance the acknowledged prefix.
    void processFast() {
        if (status != 1 || !handle || filled != sizeof(header) || packetSize <= 4) return;
        uint32_t offset;
        memcpy(&offset, packet, sizeof(offset));
        if (offset != received) return;
        streaming = true;
        packet[3] = 2;
        process(packet + 3, packetSize - 3);
    }

    void run() {
        for (;;) {
            bool pending = ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(500)) != 0;
            if (status == 1 && (cancel.load() || stalled.load() || millis() - last > 15000)) abortTransfer(3);
            if (pending && !stalled) {
                if (!fastPacket && packetSize == 1 && packet[0] == 1) cancel = false;
                if (!cancel) {
                    if (fastPacket) processFast();
                    else process(packet, packetSize);
                }
            }
            accepted = received;
            result = status;
            if (pending) xSemaphoreGive(done);
        }
    }

public:
    void begin() {
        done = xSemaphoreCreateBinary();
        if (!done || xTaskCreate([](void *self) { static_cast<BenchOta*>(self)->run(); },
                "ota_worker", 12288, this, 4, &worker) != pdPASS) stalled = true;
    }
    bool ready() const { return !stalled.load() && worker != nullptr; }
    bool paused() const { return streaming.load() && ready(); }
    bool updating() const { return result == 1 || result == 2; }
    void (*beforeStart)() = nullptr;
    void attachFast(BLECharacteristic *c) { fast = c; fast->setCallbacks(this); }
    void disconnect() { cancel = true; }
    void onWrite(BLECharacteristic *c) override {
        if (!ready()) return;
        fastPacket = c == fast;
        size_t n = c->getLength();
        if (!fastPacket && n == 1 && c->getData()[0] == 1 && beforeStart) beforeStart();
        if (!n || n > sizeof(packet)) { packet[0] = 0; packetSize = 1; }
        else { memcpy(packet, c->getData(), n); packetSize = n; }
        xTaskNotifyGive(worker);
        // Do not allow the immediately following status read to overtake work.
        if (xSemaphoreTake(done, pdMS_TO_TICKS(8000)) != pdTRUE) stalled = true;
    }
    void onRead(BLECharacteristic *c) override {
        uint8_t reply = ready() ? result.load() : 3;
        if (c == fast) {
            uint8_t ack[5] = {reply};
            uint32_t offset = accepted.load();
            memcpy(ack + 1, &offset, sizeof(offset));
            c->setValue(ack, sizeof(ack));
        } else c->setValue(&reply, 1);
    }
    void tick() {
        if (rebootAt && int32_t(millis() - rebootAt.load()) >= 0) ESP.restart();
    }
};
