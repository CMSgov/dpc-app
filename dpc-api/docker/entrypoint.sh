#!/usr/bin/env sh

set -e

bootstrap_config() {
  # Create the config directory
  mkdir -p /config

  # Sync the aws bucket
  bucket=$(aws ssm get-parameter --name /dpc/"$ENV"/config_bucket --query Parameter.Value --output text)
  aws s3 sync "s3://$bucket" config/
}

configure_one_ecosystem_truststore() {
  [ -n "${ONE_ECOSYSTEM_CA_CERTIFICATE_CHAIN:-}" ] || return 0

  truststore_dir="/tmp/dpc-api-cacerts"
  truststore="$truststore_dir/cacerts"
  mkdir -p "$truststore_dir"
  rm -f "$truststore_dir"/*.pem

  # Preserve public CAs
  cp "$JAVA_HOME/lib/security/cacerts" "$truststore"
  chmod 755 "$truststore_dir"
  chmod 644 "$truststore"

  # This sucks but makes it available to java
  printf '%s\n' "$ONE_ECOSYSTEM_CA_CERTIFICATE_CHAIN" |
    awk -v dir="$truststore_dir" '
      /-----BEGIN CERTIFICATE-----/ { file = dir "/ca-" ++count ".pem" }
      file { print > file }
      /-----END CERTIFICATE-----/ { close(file); file = "" }
      END { if (!count || file != "") exit 1 }
    '

  for certificate in "$truststore_dir"/*.pem; do
    JAVA_TOOL_OPTIONS='' keytool -importcert -noprompt \
      -alias "one-ecosystem-${certificate##*/}" \
      -file "$certificate" -keystore "$truststore" -storepass changeit
  done

  rm "$truststore_dir"/*.pem

  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Djavax.net.ssl.trustStore=$truststore -Djavax.net.ssl.trustStorePassword=changeit"
}

if [ -n "$JACOCO" ]; then
  JACOCO="-javaagent:/org.jacoco.agent-runtime.jar=destfile=/jacoco-report/jacoco-it.exec"
else
  JACOCO=""
fi

if [ -n "$BOOTSTRAP" ]; then
  echo "Bootstrapping image from S3"
  bootstrap_config
fi

JAVA_CLASSES="-cp /app/resources:/app/classes:/app/libs/* gov.cms.dpc.api.DPCAPIService"

# If we have a DD license, enable the agent
if [ -n "$DD_API_KEY" ]; then
  DD_AGENT="-javaagent:/opt/dd-java-agent.jar"
else
  DD_AGENT=""
fi

# set env vars for Dropwizard application
set -o allexport
ENV_FILE="/app/resources/${ENV}.application.env"
echo "Exporting env file ${ENV_FILE}"
# shellcheck source=/dev/null
. "$ENV_FILE"
set +o allexport

configure_one_ecosystem_truststore

CONF_FILE="/app/resources/application.yml"

if [ $DB_MIGRATION -eq 1 ]; then
  echo "Migrating the database"
  eval java "${JAVA_CLASSES}" queuedb migrate ${CONF_FILE} --migrations "/app/resources/migrations/queue.migrations.xml"
  eval "java ${CONF_FLAGS} ${JAVA_CLASSES} db migrate ${CONF_FILE}"
fi

if [ "$DEBUG_MODE" = "true" ]; then
  echo "Setting debug mode"
  DEBUG_FLAGS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005"
else
  DEBUG_FLAGS=""
fi

CMDLINE="java ${CONF_FLAGS} ${DEBUG_FLAGS} ${JACOCO} ${DD_AGENT} ${JAVA_CLASSES}"

# Make sure volumes in our persisted environments are writeable by nobody
if [ -d "/app/data" ]; then chown nobody:nobody /app/data; fi
if [ -d "/config" ]; then chown nobody:nobody /config; fi
if [ -d "/tmp" ]; then chown nobody:nobody /tmp; fi
if [ -d "/tmp/ddprof_nobody" ]; then chown nobody:nobody /tmp/ddprof_nobody; fi

echo "Running server via entrypoint as nobody!"
# Note: -E preserves "most" env variables, but not all.  Ones deemed sensitive, like ENV need to be passed explicitly.
exec sudo -E -u nobody ENV="$ENV" JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-}" ${CMDLINE} "$@" "${CONF_FILE}"
