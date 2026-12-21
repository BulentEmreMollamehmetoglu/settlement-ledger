"""Exercise the live Spring Boot demo with Python 3 standard library."""
import json
import urllib.request
import urllib.error
import uuid
import sys
base = sys.argv[1].rstrip("/") if len(sys.argv) > 1 else "http://127.0.0.1:8080"
def request(path, payload=None):
    headers = {"Content-Type": "application/json"}
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(base + "/api" + path, data=data, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=5) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)
def balances():
    status, rows = request("/balances")
    assert status == 200
    return {(r["account"], r["asset"]):r["units"] for r in rows}
bid = "sample-" + uuid.uuid4().hex[:10]
prefix = "/batches/" + bid
before = balances()
assert request("/batches", {"batchId":bid})[0] == 200
trade = {"eventId": bid+"-a", "buyer":"ALPHA", "seller":"BETA", "instrument":"ACME", "quantity":8, "priceCents":8000}
assert request(prefix+"/trades", trade)[1]["replay"] is False
assert request(prefix+"/trades", trade)[1]["replay"] is True
opposing = dict(trade,eventId=bid+"-b",buyer="BETA",seller="ALPHA",quantity=6)
assert request(prefix+"/trades",opposing)[0] == 200
opened=request(prefix)[1]
assert len(opened["trades"]) == 2 and len(opened["netObligations"]) == 4 and not opened["ledger"]
print("CAPTURE 2 events; duplicate replay did not add a third; 4 net obligations")
code,error=request(prefix+"/settle",{"simulateFailureAfterCash":True})
assert code == 503 and error["code"] == "SIMULATED_FAILURE"
postfault=request(prefix)[1]
assert balances()==before and not postfault["ledger"] and postfault["status"]=="OPEN"
assert any(a["type"]=="ATTEMPT_ROLLED_BACK" for a in postfault["audit"])
print("FAULT 503; cash and securities unchanged; ledger empty; OPEN")
result=request(prefix+"/settle",{"simulateFailureAfterCash":False})
assert result==(200,{"batchId":bid,"status":"SETTLED","replay":False})
settled=balances()
assert settled[("ALPHA","USD")]==before[("ALPHA","USD")]-16000
assert settled[("ALPHA","ACME")]==before[("ALPHA","ACME")]+2
assert settled[("BETA","USD")]==before[("BETA","USD")]+16000
assert settled[("BETA","ACME")]==before[("BETA","ACME")]-2
assert request(prefix+"/settle",{"simulateFailureAfterCash":False})[1]["replay"] is True
assert balances()==settled
assert request(prefix+"/reconciliation")[1]["consistent"] is True
print("RETRY SETTLED; ALPHA +2 ACME / -$160; BETA -2 ACME / +$160")
print("REPLAY unchanged; reconciliation consistent")
