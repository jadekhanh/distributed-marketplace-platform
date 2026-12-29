#!/usr/bin/env python3
"""
The demonstration's synthetic business data, through the public HTTPS routes only, from the owner's machine.

  demo.py create --ip A --state FILE [--cafile ca.pem]   seller, product, image, buyer, one confirmed order
  demo.py verify --ip A --state FILE [--cafile ca.pem]   after a release change: all of it is still there and behaves
  demo.py order  --ip A --state FILE [--cafile ca.pem]   one more confirmed order on the release now running

Through a Session Manager tunnel (tunnel.py): --ip 127.0.0.1 --port 8443 --cafile the file it saved.

The certificate is always verified. The state file (mode 600, keep it outside the repository) holds the synthetic
accounts' passwords. No token, password or presigned URL is printed.
"""
import argparse, datetime, http.client, json, os, pathlib, re, secrets, sys, time, urllib.error, urllib.request, uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stack as stacks
from common import DeployError, write_private

# One white, opaque pixel (8-bit RGBA), no metadata chunks. The catalog service decodes the whole file, so every
# chunk CRC and the zlib checksum have to be right (test_stack.DemoImage).
PNG = bytes.fromhex("89504e470d0a1a0a0000000d4948445200000001000000010806000000"
                    "1f15c4890000000b4944415478da63f80f040009fb03fd68fa1ccc0000000049454e44ae426082")
# The only server texts a failure repeats. Anything else is counted, not shown: it could echo a request.
KNOWN_ERRORS = frozenset((
    "Image file is required", "Image file is too large", "Image file is damaged or unreadable",
    "Image dimensions are too large", "Declared content type does not match the file",
    "Only JPEG and PNG images are accepted", "Product not found",
    "You do not have permission to modify this product", "Image storage is temporarily unavailable",
    "Access Denied") + tuple(http.client.responses.values()))
ADDRESS = {"recipientName": "Demo Buyer", "street": "1 Synthetic Way", "city": "Testville", "state": "TS",
           "postalCode": "00000", "country": "Testland", "phone": "000-000-0000", "saveAddress": False}
PLACE = ("mutation($r:PlaceOrderRequest!,$k:String!){placeOrder(request:$r,idempotencyKey:$k){id status}}")


def require(condition, what):
    if not condition:
        raise DeployError(what)


def server_errors(data):
    """What an error response says, limited to known texts and classification codes."""
    try:
        document = json.loads(data)
        errors = document.get("errors") or [document.get("error")]
        said = []
        for error in errors[:3]:
            error = error if isinstance(error, dict) else {"message": error}
            kind = (error.get("extensions") or {}).get("classification")
            if isinstance(kind, str) and re.fullmatch(r"[A-Za-z_]{1,40}", kind):
                said.append(kind)
            if error.get("message") in KNOWN_ERRORS:
                said.append(error["message"])
        if said:
            return "; ".join(said)
    except (ValueError, TypeError, AttributeError):
        pass
    return "no recognised error text (%d bytes withheld)" % len(data)


def failure(service, operation, status, data, seconds):
    return "%s %s: HTTP %s after %.1fs at %s: %s" % (
        service, operation, int(status), seconds,
        datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), server_errors(data))


def fetch_url(url):
    try:
        with urllib.request.urlopen(url, timeout=20) as answer:
            return answer.read()
    except urllib.error.HTTPError as e:  # the URL carries a signature: never print it, nor the answer
        raise DeployError("the presigned image URL answered HTTP %d" % e.code) from None
    except (urllib.error.URLError, OSError) as e:
        raise DeployError("the presigned image URL could not be read (%s)" % type(e).__name__) from None


class Demo:
    def __init__(self, ask, fetch=fetch_url, say=print, sleep=time.sleep):
        self.ask, self.fetch, self.say, self.sleep = ask, fetch, say, sleep
        self.timings = {"imageUploadSeconds": None, "imageRetrievalSeconds": []}

    def request(self, service, operation, path, body, headers):
        """(status, body, seconds); a transport failure names what was being done."""
        began = time.monotonic()
        try:
            status, data = self.ask(path, body, headers)
        except (OSError, http.client.HTTPException) as e:
            raise DeployError("%s %s: %s after %.1fs" % (service, operation, type(e).__name__,
                                                        time.monotonic() - began)) from None
        return status, data, time.monotonic() - began

    def gql(self, service, query, variables=None, token=None):
        headers = {"Authorization": "Bearer " + token} if token else {}
        operation = re.search(r"\{\s*(\w+)", query)
        operation = operation.group(1) if operation else "request"
        status, data, seconds = self.request(service, operation, "/%s/graphql" % service,
                                             json.dumps({"query": query, "variables": variables or {}}), headers)
        try:
            document = json.loads(data)
            errors = document.get("errors")
            usable = status == 200 and not errors and document.get("data") is not None
        except (ValueError, AttributeError):
            usable = False
        require(usable, "" if usable else failure(service, operation, status, data, seconds))
        return document["data"]

    def wait(self, what, probe, seconds=90):
        for _ in range(seconds // 2):
            if probe():
                return
            self.sleep(2)
        raise DeployError("timed out waiting for " + what)

    def login(self, email, password):
        return self.gql("auth", "mutation($r:LoginRequest){login(request:$r){token}}",
                        {"r": {"email": email, "password": password}})["login"]["token"]

    def register(self, email, password):
        return self.gql("auth", "mutation($r:RegisterRequest){register(request:$r){token}}",
                        {"r": {"email": email, "password": password, "firstName": "Demo",
                               "lastName": "User"}})["register"]["token"]

    def confirmed_order(self, state, token):
        """One unit in the cart, ordered, and followed until the saga confirms it."""
        self.wait("an empty cart", lambda: not self.gql("cart", "{getCart{items{id}}}", None, token)["getCart"]["items"])
        self.gql("cart", "mutation($r:AddToCartRequest!){addToCart(request:$r){id}}",
                 {"r": {"productId": state["product"], "quantity": 1}}, token)
        key = str(uuid.uuid4())
        order = self.gql("order", PLACE, {"r": ADDRESS, "k": key}, token)["placeOrder"]["id"]
        self.wait("order %s to be confirmed" % order, lambda: self.gql(
            "order", "query($id:ID!){findById(id:$id){status}}", {"id": order}, token)["findById"]["status"]
            == "CONFIRMED")
        # the consumers finish after the order is confirmed: leave nothing in flight
        self.wait("the notifications of order %s" % order, lambda: self.notifications(token, order) == 3)
        self.wait("the cart to be cleared", lambda: not self.gql("cart", "{getCart{items{id}}}", None, token)[
            "getCart"]["items"])
        return {"id": order, "key": key}

    def notifications(self, token, order):
        found = self.gql("notification", "{findAllNotifications{message}}", None, token)["findAllNotifications"]
        return sum(bool(re.search(r"#%s\b" % order, n["message"])) for n in found)

    def image(self, state):
        product = self.gql("catalog", "query($id:ID!){product(id:$id){images{url}}}", {"id": state["product"]})
        signed = [i["url"] for i in product["product"]["images"] if "X-Amz-Signature" in i["url"]]
        require(len(signed) == 1, "the product has %d presigned image URLs, not one" % len(signed))
        began = time.monotonic()
        found = self.fetch(signed[0])
        self.timings["imageRetrievalSeconds"].append(round(time.monotonic() - began, 3))
        require(found == PNG, "the uploaded image cannot be read back: %d bytes, %d uploaded" % (len(found), len(PNG)))

    def create(self):
        run = secrets.token_hex(4)
        state = {"password": "Aa1!" + secrets.token_hex(12), "seller": "seller-%s@demo.example.test" % run,
                 "buyer": "buyer-%s@demo.example.test" % run}
        token = self.register(state["seller"], state["password"])
        self.gql("seller", "mutation($r:CreateSellerProfileRequest!){createSellerProfile(request:$r){id}}",
                 {"r": {"storeName": "Demo " + run, "description": "synthetic"}}, token)
        seller = self.login(state["seller"], state["password"])  # the SELLER role is in a new token
        category = self.gql("catalog", "mutation($r:CreateCategoryRequest!){createCategory(request:$r){id}}",
                            {"r": {"name": "Demo " + run, "description": "synthetic"}}, seller)["createCategory"]["id"]
        state["product"] = self.gql(
            "catalog", "mutation($r:CreateProductRequest!){createProduct(request:$r){id}}",
            {"r": {"name": "Demo plushie " + run, "description": "synthetic", "price": 25.0, "quantity": 20,
                   "categoryId": category, "url": ["https://images.example.test/%s.png" % run]}}, seller)[
            "createProduct"]["id"]
        body = (b"--B\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.png\"\r\n"
                b"Content-Type: image/png\r\n\r\n" + PNG + b"\r\n--B--\r\n")
        status, data, seconds = self.request("catalog", "image upload", "/catalog/products/%s/images" % state["product"],
                                             body, {"Content-Type": "multipart/form-data; boundary=B",
                                                    "Authorization": "Bearer " + seller})
        require(status == 200, failure("catalog", "image upload", status, data, seconds))
        self.timings["imageUploadSeconds"] = round(seconds, 3)
        self.image(state)
        buyer = self.register(state["buyer"], state["password"])
        state["orders"] = [self.confirmed_order(state, buyer)]
        self.say("created: product %s with its image, order %s CONFIRMED" % (state["product"], state["orders"][0]["id"]))
        return state

    def verify(self, state):
        buyer, seller = (self.login(state[who], state["password"]) for who in ("buyer", "seller"))
        sold = self.gql("seller", "{sellerDashboard{orders{id}}}", None, seller)["sellerDashboard"]["orders"]
        for order in state["orders"]:
            found = self.gql("order", "query($id:ID!){findById(id:$id){status}}", {"id": order["id"]}, buyer)
            require(found["findById"]["status"] == "CONFIRMED", "order %s is no longer CONFIRMED" % order["id"])
            again = self.gql("order", PLACE, {"r": ADDRESS, "k": order["key"]}, buyer)["placeOrder"]["id"]
            require(str(again) == str(order["id"]), "the idempotency key of order %s made another order" % order["id"])
            require(self.notifications(buyer, order["id"]) == 3,
                    "notifications of order %s are not all there" % order["id"])
            require(str(order["id"]) in [str(o["id"]) for o in sold], "the dashboard lost order %s" % order["id"])
        self.image(state)
        self.say("verified: both logins, %d order(s) with idempotency keys, notifications, dashboard, image"
                 % len(state["orders"]))

    def order(self, state):
        state["orders"].append(self.confirmed_order(state, self.login(state["buyer"], state["password"])))
        self.say("new order %s CONFIRMED" % state["orders"][-1]["id"])
        return state


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("create", "verify", "order"))
    p.add_argument("--ip", required=True)
    p.add_argument("--port", type=int, default=443)
    p.add_argument("--state", required=True)
    p.add_argument("--cafile")
    a = p.parse_args(argv)
    path = pathlib.Path(a.state).expanduser().resolve()
    demo = Demo(lambda url, body, headers: stacks.call(a.ip, url, body, headers, cafile=a.cafile, port=a.port,
                                                        connect=a.ip))
    try:
        require(not str(path).startswith(str(pathlib.Path(__file__).resolve().parents[2]) + os.sep),
                "keep the state file outside the repository")
        if a.action == "create":
            require(not path.exists(), "the state file exists: use another name")
            state = demo.create()
        else:
            state = json.loads(path.read_text())
            if a.action == "verify":
                demo.verify(state)
            else:
                demo.order(state)
        write_private(str(path), json.dumps(state) + "\n", 0o600)
    except (DeployError, OSError, KeyError, ValueError) as e:
        sys.exit("FAILED: %s" % (e if isinstance(e, DeployError) else type(e).__name__))


if __name__ == "__main__":
    main()
