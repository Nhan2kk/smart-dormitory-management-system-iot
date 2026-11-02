#pragma once

// Copy this file to secrets.h. Never commit secrets.h.
#define IOT_WIFI_SSID "your-wifi-ssid"
#define IOT_WIFI_PASSWORD "your-wifi-password"
#define IOT_DEVICE_SECRET "replace-with-the-IOT_DEVICE_KEY-from-server"

// PEM root CA that validates the certificate used by sdms-server.duckdns.org
// (Let's Encrypt: ISRG Root X1). Used by both HTTPS and MQTT/TLS.
#define IOT_TLS_ROOT_CA R"EOF(
-----BEGIN CERTIFICATE-----
paste-the-trusted-root-ca-chain-here
-----END CERTIFICATE-----
)EOF"

// MQTT broker. Username is DEVICE_ID; the password comes from
// deploy/mosquitto/manage-device.sh add <DEVICE_ID> on the server.
// Leave the password empty to keep sending over HTTPS only.
#define IOT_MQTT_URI "mqtts://sdms-server.duckdns.org:8883"
#define IOT_MQTT_PASSWORD ""
