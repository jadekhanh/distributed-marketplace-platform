#!/usr/bin/env bash
# Writes Application main class for a service module
set -euo pipefail
SERVICE=$1
PKG=$2
CLASS="$(tr '[:lower:]' '[:upper:]' <<< ${PKG:0:1})${PKG:1}Application"
CLASS="${CLASS/service/Service}"
# fix naming: authservice -> AuthServiceApplication
case $PKG in
  authservice) CLASS="AuthServiceApplication";;
  catalogservice) CLASS="CatalogServiceApplication";;
  cartservice) CLASS="CartServiceApplication";;
  sellerservice) CLASS="SellerServiceApplication";;
  notificationservice) CLASS="NotificationServiceApplication";;
  reviewservice) CLASS="ReviewServiceApplication";;
esac
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cat > "$ROOT/$SERVICE/src/main/java/com/jade/$PKG/$CLASS.java" <<EOF
package com.jade.$PKG;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class $CLASS {

    public static void main(String[] args) {
        SpringApplication.run($CLASS.class, args);
    }
}
EOF
echo "Wrote $CLASS"
