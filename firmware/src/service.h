// Included inside main.cpp's anonymous namespace. The only path to GPIO4 is
// a bounded physical-button test. The automatic calculation never drives it.
class ServiceControl : public BLECharacteristicCallbacks {
    static constexpr int output = 4, channel = 0;
    SemaphoreHandle_t lock = nullptr;
    bool ready = false, consumed = true;
    uint8_t mode = 0, duty = 0, reason = 0, sequence = 0, target = 0;
    uint32_t started = 0, released = 0;
    float filtered = 0;
    bool initialized = false;

    void off(uint8_t why) {
        if (mode == 1) {
            ledcWrite(channel, 0);
            ledcDetachPin(output);
            pinMode(output, OUTPUT);
            digitalWrite(output, LOW);
        }
        mode = duty = target = 0;
        reason = why;
        initialized = false;
    }
    void checkInterlock() {
            xSemaphoreTake(lock, portMAX_DELAY);
            const uint32_t now = millis();
            const bool held = digitalRead(9) == LOW;
            if (held) released = now;
            else if (now - released >= 100) consumed = false;
            if (mode && (!connected || ota.updating())) off(0);
            if (mode == 1 && (!held || now - started >= 2000)) off(2);
            xSemaphoreGive(lock);
    }
    void guard() {
        for (;;) {
            checkInterlock();
            vTaskDelay(pdMS_TO_TICKS(10));
        }
    }
public:
#ifdef BASBOOST_HOST_TEST
    void checkInterlockForTest() { checkInterlock(); }
#endif
    void begin() {
        pinMode(output, OUTPUT);
        digitalWrite(output, LOW);
        lock = xSemaphoreCreateMutex();
        ready = lock && xTaskCreate([](void *self) { static_cast<ServiceControl*>(self)->guard(); },
            "test_guard", 4096, this, 5, nullptr) == pdPASS;
    }
    void stop() {
        if (!ready) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        off(0);
        consumed = true;
        xSemaphoreGive(lock);
    }
    void onWrite(BLECharacteristic *c) override {
        if (!ready) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        const auto p = c->getData();
        if (c->getLength() != 4 || !connected || ota.updating()) off(3);
        else {
            sequence = p[3];
            off(0);
            if (p[0] == 1 && p[1] >= 10 && p[1] <= 40 && p[2] >= 5 && p[2] <= 40) {
                if (digitalRead(9) != LOW || consumed) reason = 1;
                else {
                    consumed = true;
                    if (ledcSetup(channel, p[1], 13) <= 0) reason = 3;
                    else {
                        ledcWrite(channel, 0);
                        ledcAttachPin(output, channel);
                        started = millis();
                        mode = 1;
                        duty = p[2];
                        ledcWrite(channel, (8191u * duty + 50) / 100);
                    }
                }
            } else if (p[0] == 2 && p[1] >= 50 && p[1] <= 150 && p[1] % 5 == 0 && !p[2]) {
                mode = 2;
                target = p[1];
            } else if (p[0] != 0) reason = 3;
        }
        xSemaphoreGive(lock);
    }
    void sample(Frame &f, const MapSettings &m) {
        const float mv = f.millivolts * m.ratio / 1000.f + m.offset;
        const float absolute = (mv / m.supply + .00842f) / .002421f;
        const float gauge = absolute - m.atmosphere / 10.f;
        f.pressure = lroundf(gauge);
        if (!ready) { f.reason = 3; return; }
        xSemaphoreTake(lock, portMAX_DELAY);
        if (mode == 2) {
            if (!f.raw || f.raw >= 4095 || !f.millivolts || f.millivolts >= 2500 || absolute < 20 || absolute > 400) off(4);
            else {
                filtered = initialized ? filtered + (gauge - filtered) * 50.f / (50 + m.filter) : gauge;
                initialized = true;
                // Bench-only proportional preview, not calibrated for any actuator.
                if (target > 50 && gauge >= 0 && gauge < target && filtered > 0)
                    f.calculated = lroundf(constrain((target - filtered) * 0.5f, 0.f, 40.f));
            }
        }
        f.mode = mode; f.duty = duty; f.reason = reason; f.sequence = sequence; f.target = target;
        xSemaphoreGive(lock);
    }
} serviceControl;

void stopService() { serviceControl.stop(); }
