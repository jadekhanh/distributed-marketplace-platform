#!/usr/bin/env bash
# Builds local Docker images for all marketplace microservices (Kubernetes / Docker Desktop).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SERVICES=(
  order-service
  inventory-service
  payment-service
  auth-service
  catalog-service
  cart-service
  seller-service
  notification-service
  review-service
)

for service in "${SERVICES[@]}"; do
  echo "Building marketplace-${service}:latest ..."
  docker build \
    --build-arg "SERVICE_MODULE=${service}" \
    -t "marketplace-${service}:latest" \
    -f "${ROOT}/Dockerfile" \
    "${ROOT}"
done

echo "All service images built. Deploy with: kubectl apply -k k8s/"
