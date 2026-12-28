#!/bin/sh
# Starts the bundled MQTT broker with its access control (Mosquitto's dynamic security plugin).
# The control API fills in the users and their topics; this only creates the account it uses.
set -eu
: "${MQTT_ADMIN_PASSWORD:?set the password of the account with which the platform manages broker users}"
: "${MQTT_ADMIN_USERNAME:=dataturntable-admin}"
state=/mosquitto/data/dynamic-security.json
stamp=/mosquitto/data/dynamic-security.admin
wanted=$(printf '%s:%s' "$MQTT_ADMIN_USERNAME" "$MQTT_ADMIN_PASSWORD" | sha256sum | cut -d' ' -f1)
# A new password starts from scratch: the control API adds the users again within a minute.
if [ ! -s "$state" ] || [ "$(cat "$stamp" 2>/dev/null)" != "$wanted" ]; then
  rm -f "$state"
  mosquitto_ctrl dynsec init "$state" "$MQTT_ADMIN_USERNAME" "$MQTT_ADMIN_PASSWORD" >/dev/null
  printf '%s' "$wanted" > "$stamp"
fi
unset MQTT_ADMIN_PASSWORD
exec /docker-entrypoint.sh /usr/sbin/mosquitto -c /mosquitto/config/mosquitto.conf
