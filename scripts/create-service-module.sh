#!/usr/bin/env bash
# Creates a Spring Boot service module skeleton
set -euo pipefail

SERVICE=$1
PORT=$2
PACKAGE=$3
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

mkdir -p "$ROOT/$SERVICE/src/main/java/com/jade/$PACKAGE"
mkdir -p "$ROOT/$SERVICE/src/main/resources/graphql"
mkdir -p "$ROOT/$SERVICE/src/main/resources/db/migration"   # Flyway migrations (V1__*.sql) are required: ddl-auto is validate
mkdir -p "$ROOT/$SERVICE/src/test/resources"

cat > "$ROOT/$SERVICE/pom.xml" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>com.jade</groupId>
        <artifactId>distributed-marketplace-platform</artifactId>
        <version>0.0.1-SNAPSHOT</version>
    </parent>
    <artifactId>$SERVICE</artifactId>
    <name>$SERVICE</name>
    <dependencies>
        <dependency>
            <groupId>com.jade</groupId>
            <artifactId>shared-kafka-events</artifactId>
            <version>\${project.version}</version>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-data-jpa</artifactId>
        </dependency>
        <dependency>
            <groupId>com.mysql</groupId>
            <artifactId>mysql-connector-j</artifactId>
            <scope>runtime</scope>
        </dependency>
        <dependency>
            <groupId>org.flywaydb</groupId>
            <artifactId>flyway-core</artifactId>
            <scope>runtime</scope>
        </dependency>
        <dependency>
            <groupId>org.flywaydb</groupId>
            <artifactId>flyway-mysql</artifactId>
            <scope>runtime</scope>
        </dependency>
        <dependency>
            <groupId>com.h2database</groupId>
            <artifactId>h2</artifactId>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-test</artifactId>
            <scope>test</scope>
        </dependency>
    </dependencies>
    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
                <configuration>
                    <classifier>exec</classifier>
                </configuration>
            </plugin>
        </plugins>
    </build>
</project>
EOF

# shellcheck disable=SC2034  # kept for reference; write-application.sh creates the class
APP_CLASS="$(echo "$PACKAGE" | sed -r 's/(^|_|-)([a-z])/\U\2/g' | sed 's/_//g')Application"
# simpler: use fixed naming in caller

cat > "$ROOT/$SERVICE/src/main/resources/application.yml" <<EOF
spring:
  application:
    name: $SERVICE
  datasource:
    url: jdbc:mysql://\${MYSQL_HOST:localhost}:\${MYSQL_PORT:3306}/\${MYSQL_DATABASE:jade_and_plushies_gang_marketplace}
    username: \${MYSQL_USER}
    password: \${MYSQL_PASSWORD}
  jpa:
    hibernate:
      ddl-auto: validate
    open-in-view: false
  flyway:
    enabled: true
server:
  port: \${SERVER_PORT:$PORT}
management:
  endpoints:
    web:
      exposure:
        include: health,info
EOF

cat > "$ROOT/$SERVICE/src/test/resources/application-test.yml" <<EOF
spring:
  datasource:
    url: jdbc:h2:mem:marketplace_test;DB_CLOSE_DELAY=-1;MODE=MySQL
    driver-class-name: org.h2.Driver
    username: sa
    password:
  jpa:
    hibernate:
      ddl-auto: update
  flyway:
    enabled: false
EOF

echo "Created skeleton for $SERVICE on port $PORT"
