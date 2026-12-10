#pragma once

// Every word the round display shows, in one place. The language is chosen
// when the firmware is built: -DMOTO_UI_LANGUAGE=en (default), nl or zh.
// The built-in Montserrat fonts only cover ASCII, so English and Dutch text
// must stay plain ASCII (no accents). Chinese subtitles use the generated
// moto_font_nav_16 subset; add new Chinese characters there
// (scripts/generate_fonts.sh) before using them.

namespace moto::ui_text {

struct Text {
    // Connection screens (title + subtitle).
    const char *waiting_title;
    const char *waiting_subtitle;
    const char *connecting_title;
    const char *connecting_subtitle;
    const char *connected_title;
    const char *connected_subtitle;
    const char *ready_title;
    const char *ready_subtitle;
    const char *planning_title;
    const char *planning_subtitle;
    bool subtitles_need_cjk_font;

    // Navigation status line.
    const char *demo_ride;
    const char *acquiring_gps;
    const char *rerouting;
    const char *route_cached;
    const char *arrived;
    const char *no_hotspot;

    // Speed and compass pages.
    const char *speed;
    const char *live_speed;
    const char *cardinal[8];  // N, NE, E, SE, S, SW, W, NW
    const char *compass_letters[4];  // N, E, S, W

    // Music page.
    const char *music;
    const char *phone_not_connected;
    const char *like;
    const char *liked;

    // Camera page.
    const char *camera;
    const char *camera_title;
    const char *camera_battery_unknown;
    const char *camera_battery_format;  // one %d, then a literal %%
    const char *cam_disconnected;
    const char *cam_connecting;
    const char *cam_unavailable;
    const char *cam_ready;
    const char *cam_recording;
    const char *cam_starting;
    const char *cam_stopping;
    const char *cam_start_failed;
    const char *cam_stop_failed;
    const char *cam_status_unknown;
    const char *cam_last_stopped;
    const char *cam_last_started;
    const char *cam_pre_recording;
    const char *record;
    const char *stop;

    // Power and charging.
    const char *power_off;
    const char *charging;
    const char *full;
    const char *usb_power;
};

inline constexpr Text kEnglish{
    "Waiting for phone", "Open the app on your phone",
    "Connecting", "Setting up the link",
    "Connected", "Link established",
    "Ready to ride", "Choose a destination on your phone",
    "Building route", "Planning your route",
    false,
    "DEMO RIDE", "ACQUIRING GPS", "REROUTING", "ROUTE CACHED", "ARRIVED", "NO HOTSPOT",
    "SPEED", "LIVE SPEED",
    {"N", "NE", "E", "SE", "S", "SW", "W", "NW"},
    {"N", "E", "S", "W"},
    "MUSIC", "PHONE NOT CONNECTED", "LIKE", "SENT",
    "Camera", "CAMERA", "CAMERA  --%", "CAMERA  %d%%",
    "DISCONNECTED", "CONNECTING", "UNAVAILABLE", "READY", "RECORDING", "STARTING", "STOPPING",
    "START FAILED", "STOP FAILED", "STATUS UNKNOWN", "LAST: STOPPED", "LAST: STARTED", "PRE-REC",
    "RECORD", "STOP",
    "POWER OFF", "CHARGING", "FULL", "USB POWER",
};

inline constexpr Text kDutch{
    "Wacht op telefoon", "Open de app op je telefoon",
    "Verbinden", "Verbinding wordt gemaakt",
    "Verbonden", "Verbinding gelukt",
    "Klaar voor de rit", "Kies een bestemming op je telefoon",
    "Route plannen", "Je route wordt berekend",
    false,
    "DEMORIT", "GPS ZOEKEN", "NIEUWE ROUTE", "ROUTE OPGESLAGEN", "AANGEKOMEN", "GEEN HOTSPOT",
    "TEMPO", "ACTUELE SNELHEID",
    {"N", "NO", "O", "ZO", "Z", "ZW", "W", "NW"},
    {"N", "O", "Z", "W"},
    "MUZIEK", "TELEFOON NIET VERBONDEN", "LIKE", "VERSTUURD",
    "Camera", "CAMERA", "CAMERA  --%", "CAMERA  %d%%",
    "NIET VERBONDEN", "VERBINDEN", "NIET BESCHIKBAAR", "GEREED", "OPNAME", "STARTEN", "STOPPEN",
    "START MISLUKT", "STOP MISLUKT", "STATUS ONBEKEND", "LAATST: GESTOPT", "LAATST: GESTART", "VOOROPNAME",
    "OPNEMEN", "STOP",
    "UITZETTEN", "OPLADEN", "VOL", "USB-STROOM",
};

// The upstream Chinese edition: English titles over Chinese subtitles.
inline constexpr Text kChinese{
    "Waiting for phone", "请打开手机应用",
    "Connecting", "正在建立连接",
    "Connected", "连接成功",
    "Ready to ride", "请在手机选择目的地",
    "Building route", "正在规划路线",
    true,
    kEnglish.demo_ride, kEnglish.acquiring_gps, kEnglish.rerouting, kEnglish.route_cached,
    kEnglish.arrived, kEnglish.no_hotspot,
    kEnglish.speed, kEnglish.live_speed,
    {"N", "NE", "E", "SE", "S", "SW", "W", "NW"},
    {"N", "E", "S", "W"},
    kEnglish.music, kEnglish.phone_not_connected, kEnglish.like, kEnglish.liked,
    kEnglish.camera, kEnglish.camera_title, kEnglish.camera_battery_unknown, kEnglish.camera_battery_format,
    kEnglish.cam_disconnected, kEnglish.cam_connecting, kEnglish.cam_unavailable, kEnglish.cam_ready,
    kEnglish.cam_recording, kEnglish.cam_starting, kEnglish.cam_stopping, kEnglish.cam_start_failed,
    kEnglish.cam_stop_failed, kEnglish.cam_status_unknown, kEnglish.cam_last_stopped,
    kEnglish.cam_last_started, kEnglish.cam_pre_recording, kEnglish.record, kEnglish.stop,
    kEnglish.power_off, kEnglish.charging, kEnglish.full, kEnglish.usb_power,
};

#if defined(MOTO_UI_LANGUAGE_NL)
inline constexpr const Text &kText = kDutch;
#elif defined(MOTO_UI_LANGUAGE_ZH)
inline constexpr const Text &kText = kChinese;
#else
inline constexpr const Text &kText = kEnglish;
#endif

}  // namespace moto::ui_text
