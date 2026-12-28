#!/usr/bin/env bash
# Writes 18 random database passwords (one per account) to the file given as $1, mode 600.
# Refuses to overwrite an existing file. Prints NO secret values; append the file to your .env yourself:
#   scripts/mysql/generate-db-passwords.sh /tmp/db-passwords.env && cat /tmp/db-passwords.env >> .env && rm /tmp/db-passwords.env
set -euo pipefail
out="${1:?usage: $0 <output-file>}"
[ ! -e "$out" ] || { echo "refusing to overwrite $out" >&2; exit 1; }
umask 077
: > "$out"
for svc in AUTH CART CATALOG INVENTORY NOTIFICATION ORDER PAYMENT REVIEW SELLER; do
  for kind in APP MIGRATION; do
    # 36 random bytes -> 48 base64 characters, all within the allowed password alphabet
    echo "MYSQL_${svc}_${kind}_PASSWORD=$(openssl rand -base64 36 | tr -d '\n')" >> "$out"
  done
done
echo "wrote 18 passwords to $out (mode 600); values not printed"
