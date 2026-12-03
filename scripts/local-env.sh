# Source this after setting emp_config_dir. This helper is used only for loopback development/test.
python3 scripts/local-config.py "$emp_config_dir"
set -a
source "$emp_config_dir/database.env"
set +a
export EMP_BOOTSTRAP_FILE="$emp_config_dir/operators.json"
export EMP_DB_PORT="${EMP_DB_PORT:-33306}"
export EMP_DB_URL="jdbc:mysql://127.0.0.1:$EMP_DB_PORT/emp?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
export EMP_DB_USER=emp
export EMP_DEMO=true
if [[ "${EMP_ENABLE_WRITES:-false}" == true && -z "${EMP_WRITE_DATA_KEY:-}" ]]; then
    export EMP_WRITE_DATA_KEY="$(<"$emp_config_dir/write-data.key")"
fi
