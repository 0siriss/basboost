struct ControlSettings {
    uint8_t format = 1, goal = 100, hz = 25, limit = 10, presets[3] = {70,90,110};
    uint8_t step = 1, interval50 = 3, band = 3;
    bool valid() const {
        if (format != 1 || goal < 55 || goal > 150 || goal % 5 || hz < 10 || hz > 40 || limit < 5 || limit > 40) return false;
        for (auto v : presets) if (v < 55 || v > 150 || v % 5) return false;
        return step >= 1 && step <= 3 && interval50 >= 2 && interval50 <= 10 && band >= 1 && band <= 5;
    }
};
static_assert(sizeof(ControlSettings) == 10, "control settings format");

// Isolated pneumatic bench only. Modes 1 and 3 require continuous local consent.
class ServiceControl : public BLECharacteristicCallbacks {
    static constexpr int output = 4, channel = 0;
    SemaphoreHandle_t lock = nullptr;
    bool ready = false, consumed = true;
    uint8_t mode = 0, duty = 0, reason = 0, sequence = 0, target = 0;
    uint32_t started = 0, released = 0;
    float filtered = 0;
    bool initialized = false;
    uint32_t lastSample = 0, lastStep = 0;
    uint8_t ceiling = 0, demand = 0;
    float previous = 0;
    ControlSettings saved;
    bool configured = false, switchReady = false;
    bool mapValid = false;
    uint32_t lastMap = 0;
    uint32_t lastClosed = 0, lastOpen = 0;

    void off(uint8_t why) {
        if (mode == 1 || mode == 3 || mode == 4) {
            ledcWrite(channel, 0);
            ledcDetachPin(output);
            pinMode(output, OUTPUT);
            digitalWrite(output, LOW);
        }
        mode = duty = target = demand = 0;
        reason = why;
        initialized = false;
    }
    void checkInterlock() {
            xSemaphoreTake(lock, portMAX_DELAY);
            const uint32_t now = millis();
            const bool held = digitalRead(9) == LOW;
            if (held) released = now;
            else if (now - released >= 100) consumed = false;
            const bool closed = digitalRead(5) == LOW;
            if (!closed) {
                lastOpen = now;
                if (!mode && configured && !ota.updating() && now - lastClosed >= 300) switchReady = true;
            } else {
                lastClosed = now;
                if (switchReady && now - lastOpen >= 100) {
                    switchReady = false;
                    if (!mode && !held && !ota.updating() && configured) {
                        off(0);
                        if (!mapValid || now - lastMap > 200) reason = 4;
                        else if (ledcSetup(channel, saved.hz, 13) <= 0) reason = 3;
                        else {
                            ledcWrite(channel, 0);
                            ledcAttachPin(output, channel);
                            mode = 4;
                            started = lastSample = lastStep = now;
                            target = saved.goal;
                            ceiling = saved.limit;
                        }
                    }
                }
            }
            if (mode && ((!connected && mode != 4) || ota.updating())) off(0);
            if (mode == 4 && (!closed || now - started >= 60000)) off(2);
            if (mode == 1 && (!held || now - started >= 2000)) off(2);
            if (mode == 3 && (!held || now - started >= 15000)) off(2);
            if ((mode == 1 || mode == 3 || mode == 4) && now - lastMap > 200) off(6);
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
        pinMode(5, INPUT_PULLUP);
        pinMode(output, OUTPUT);
        digitalWrite(output, LOW);
        lock = xSemaphoreCreateMutex();
        ready = lock && xTaskCreate([](void *self) { static_cast<ServiceControl*>(self)->guard(); },
            "test_guard", 4096, this, 5, nullptr) == pdPASS;
    }
    void configure(const ControlSettings &settings, bool persisted) {
        if (!ready || !settings.valid()) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        off(0);
        saved = settings;
        configured = persisted;
        switchReady = false;
        lastClosed = millis();
        lastStep = millis();
        xSemaphoreGive(lock);
    }
    void invalidateMap() {
        if (!ready) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        mapValid = false;
        if (mode) off(4);
        xSemaphoreGive(lock);
    }
    void stop(bool linkLoss = false) {
        if (!ready) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        if (mode && !(linkLoss && mode == 4)) off(0);
        if (!linkLoss) switchReady = false;
        consumed = true;
        xSemaphoreGive(lock);
    }
    void onWrite(BLECharacteristic *c) override {
        if (!ready) return;
        xSemaphoreTake(lock, portMAX_DELAY);
        const auto p = c->getData();
        const auto n = c->getLength();
        if ((n != 4 && n != 5) || !connected || ota.updating() || (mode == 4 && p[0] != 0)) off(3);
        else {
            sequence = p[3];
            switchReady = false;
            off(0);
            const bool bench = n == 5 && p[0] == 3 && p[4] >= 55 && p[4] <= 150 && p[4] % 5 == 0;
            if ((bench || (n == 4 && p[0] == 1)) && p[1] >= 10 && p[1] <= 40 && p[2] >= 5 && p[2] <= 40) {
                if (!mapValid || millis() - lastMap > 200) reason = 4;
                else if (digitalRead(9) != LOW || consumed) reason = 1;
                else {
                    consumed = true;
                    if (ledcSetup(channel, p[1], 13) <= 0) reason = 3;
                    else {
                        ledcWrite(channel, 0);
                        ledcAttachPin(output, channel);
                        started = lastSample = lastStep = millis();
                        mode = p[0];
                        if (bench) {
                            ceiling = p[2];
                            target = p[4];
                        } else {
                            duty = p[2];
                            ledcWrite(channel, (8191u * duty + 50) / 100);
                        }
                    }
                }
            } else if (n == 4 && p[0] == 2 && p[1] >= 50 && p[1] <= 150 && p[1] % 5 == 0 && !p[2]) {
                mode = 2;
                target = p[1];
                ceiling = saved.limit;
                lastStep = millis();
            } else if (p[0] != 0) reason = 3;
        }
        xSemaphoreGive(lock);
    }
    void sample(Frame &f, const MapSettings &m) {
        const float mv = f.millivolts * m.ratio / 1000.f + m.offset;
        const float absolute = (mv / m.supply + .00842f) / .002421f;
        const float gauge = absolute - m.atmosphere / 10.f;
        f.pressure = lroundf(gauge);
        const bool valid = f.raw && f.raw < 4095 && f.millivolts && f.millivolts < 2500 && absolute >= 20 && absolute <= 400;
        f.reserved = valid ? 0 : 1;
        if (!ready) { f.reason = 3; return; }
        xSemaphoreTake(lock, portMAX_DELAY);
        lastMap = millis();
        mapValid = valid;
        if (!valid && (mode == 1 || mode == 3 || mode == 4)) off(4);
        {
            uint32_t now = millis();
            const bool drive = mode == 3 || mode == 4;
            const uint8_t goal = drive || mode == 2 ? target : saved.goal;
            const uint8_t cap = drive || mode == 2 ? ceiling : saved.limit;
            if (drive && ota.updating()) off(2);
            else if (mode == 4 && (digitalRead(5) != LOW || now - started >= 60000)) off(2);
            else if (mode == 3 && (!connected || digitalRead(9) != LOW || now - started >= 15000)) off(2);
            else if (drive && now - lastSample > 200) off(6);
            else if (drive && (gauge >= goal + 10 || gauge >= 150)) off(5);
            else if (drive && initialized && (previous - gauge > 10 || (previous >= 10 && gauge < 10))) off(7);
            else {
                const float dt = now - lastSample;
                lastSample = now;
                const float rise = initialized ? gauge - previous : 0;
                previous = gauge;
                filtered = initialized && m.filter && dt > 0 ? filtered + (gauge - filtered) * dt / (dt + m.filter) : gauge;
                initialized = true;
                // NC bleed: more duty raises pressure. Raw signal overrides the filter.
                if (goal <= 50 || gauge < 10 || filtered < 10 || gauge >= goal || filtered >= goal) {
                    demand = 0;
                    lastStep = now;
                } else if (now - lastStep >= saved.interval50 * 50u) {
                    const float predicted = (gauge > filtered ? gauge : filtered) + (rise > 0 ? 2 * rise : 0);
                    if (predicted >= goal - 1) demand = demand > 3 ? demand - 3 : 0;
                    else if (predicted < goal - saved.band && demand < cap)
                        demand = demand + saved.step > cap ? cap : demand + saved.step;
                    lastStep = now;
                }
                f.calculated = demand;
                if (drive && duty != demand) {
                    duty = demand;
                    ledcWrite(channel, (8191u * duty + 50) / 100);
                }
            }
        }
        f.mode = mode; f.duty = duty; f.reason = reason; f.sequence = sequence; f.target = target ? target : saved.goal;
        xSemaphoreGive(lock);
    }
} serviceControl;

void stopService() { serviceControl.stop(); }
void linkLost() { serviceControl.stop(true); }
