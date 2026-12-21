#pragma once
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
    SemaphoreHandle_t lock = xSemaphoreCreateMutex();
    std::atomic<uint32_t> rebootAt{0};

    void abortTransfer(uint8_t reason) {
        if (handle) esp_ota_abort(handle);
        handle = 0;
        mbedtls_sha256_free(&hash);
        filled = received = 0;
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
                if (filled == sizeof(header) && !verifyManifest()) return abortTransfer(status == 5 ? 5 : 3);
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

public:
    void onWrite(BLECharacteristic *c) override {
        xSemaphoreTake(lock, portMAX_DELAY);
        auto value = c->getValue();
        process((const uint8_t*)value.data(), value.size());
        xSemaphoreGive(lock);
    }
    void onRead(BLECharacteristic *c) override {
        xSemaphoreTake(lock, portMAX_DELAY);
        c->setValue(&status, 1);
        xSemaphoreGive(lock);
    }
    void tick(bool disconnected) {
        if (rebootAt && int32_t(millis() - rebootAt.load()) >= 0) ESP.restart();
        xSemaphoreTake(lock, portMAX_DELAY);
        if (status == 1 && (disconnected || millis() - last > 15000)) abortTransfer(3);
        xSemaphoreGive(lock);
    }
};
