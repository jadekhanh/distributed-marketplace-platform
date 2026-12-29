"""The secrets of one deployment: Compose variable -> Parameter Store name. The only list of them."""
PREFIX = "/marketplace"
REGION = "us-east-2"
DB_SERVICES = ("auth", "cart", "catalog", "inventory", "notification", "order", "payment", "review", "seller")
CALLERS = ("cart", "catalog", "order", "review", "seller")


def parameters():
    result = {"MYSQL_ROOT_PASSWORD": PREFIX + "/mysql/root-password"}
    for service in DB_SERVICES:
        for kind in ("app", "migration"):
            result["MYSQL_%s_%s_PASSWORD" % (service.upper(), kind.upper())] = \
                "%s/mysql/%s/%s-password" % (PREFIX, service, kind)
    result["JWT_SECRET"] = PREFIX + "/jwt/signing-key"
    for caller in CALLERS:
        result["INTERNAL_AUTH_KEY_%s_SERVICE" % caller.upper()] = "%s/internal-auth/%s-service" % (PREFIX, caller)
    return result
