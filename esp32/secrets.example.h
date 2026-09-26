#pragma once

// Copy this file to secrets.h. Never commit secrets.h.
#define IOT_WIFI_SSID "your-wifi-ssid"
#define IOT_WIFI_PASSWORD "your-wifi-password"
#define IOT_DEVICE_SECRET "replace-with-the-IOT_DEVICE_KEY-from-server"

// PEM root CA that validates the certificate used by sdms-server.duckdns.org.
#define IOT_TLS_ROOT_CA R"EOF(
-----BEGIN CERTIFICATE-----
paste-the-trusted-root-ca-chain-here
-----END CERTIFICATE-----
)EOF"
