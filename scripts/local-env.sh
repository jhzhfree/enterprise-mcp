# Source this after setting emp_config_dir. This helper is used only for loopback development/test.
python3 scripts/local-config.py "$emp_config_dir"
EMP_KEY_PEPPER="$(
    source "$emp_config_dir/database.env"
    printf '%s' "$EMP_KEY_PEPPER"
)"
export EMP_KEY_PEPPER
export EMP_BOOTSTRAP_FILE="$emp_config_dir/operators.json"
emp_local_mysql=false
if [[ -z "${EMP_DB_URL:-}" ]]; then
    case "${EMP_DATABASE:-sqlite}" in
        sqlite)
            export EMP_DB_URL="jdbc:sqlite:$emp_config_dir/enterprise-mcp.db"
            ;;
        mysql)
            set -a
            source "$emp_config_dir/database.env"
            set +a
            export EMP_DB_PORT="${EMP_DB_PORT:-33306}"
            export EMP_DB_URL="jdbc:mysql://127.0.0.1:$EMP_DB_PORT/emp?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
            export EMP_DB_USER=emp
            emp_local_mysql=true
            ;;
        *)
            printf 'EMP_DATABASE must be sqlite or mysql.\n' >&2
            return 1
            ;;
    esac
fi
export EMP_DEMO=true
if [[ "${EMP_ENABLE_WRITES:-false}" == true && -z "${EMP_WRITE_DATA_KEY:-}" ]]; then
    export EMP_WRITE_DATA_KEY="$(<"$emp_config_dir/write-data.key")"
fi
