#!/usr/bin/env python3
"""Real HTTP load simulator for fictional evaluation actors (stdlib only).
Creates up to 300 paid READY orders inside a configurable arrival window;
riders move/ping while polling and accepting offers. Run only on your test deployment.
The API assertions are observational; database integration tests cover locking invariants.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import hmac
import json
import math
import os
import random
import threading
import re
from collections import defaultdict, Counter
import time
import urllib.error
import urllib.request
import uuid

LAT, LNG = 13.6288, 79.4192

class Client:
    def __init__(self, base_url, secret):
        self.base = base_url.rstrip("/")
        self.secret = secret
        self.metrics = defaultdict(list)
        self.statuses = defaultdict(Counter)
        self.metric_lock = threading.Lock()
    def call(self, method, path, actor=None, body=None, headers=None, raw=None):
        start=time.monotonic()
        result=self._call(method,path,actor,body,headers,raw)
        route=method+' '+re.sub(r'[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}',':id',path)
        with self.metric_lock:
            self.metrics[route].append(time.monotonic()-start)
            self.statuses[route][str(result[0])]+=1
        return result
    def report(self):
        with self.metric_lock:
            return {route:{'count':len(samples),'status_counts':dict(self.statuses[route]),'p95_seconds':round(sorted(samples)[max(0,math.ceil(.95*len(samples))-1)],3)} for route,samples in sorted(self.metrics.items())}
    def _call(self, method, path, actor=None, body=None, headers=None, raw=None):
        data = raw if raw is not None else (json.dumps(body, separators=(",", ":")).encode() if body is not None else None)
        h = dict(headers or {})
        if data is not None:
            h["Content-Type"] = "application/json"
        if actor:
            h["Authorization"] = "Bearer " + actor["token"]
        req = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                b = r.read()
                return r.status, json.loads(b) if b else {}
        except urllib.error.HTTPError as e:
            b = e.read()
            try:
                return e.code, json.loads(b) if b else {}
            except ValueError:
                return e.code, {"error": b.decode(errors="replace")[:120]}
        except (OSError, ValueError) as e:
            return 0, {"error": str(e)}
    def post(self,path,actor=None,body=None,headers=None):
        return self.call("POST",path,actor,body,headers)
    def get(self,path,actor=None):
        return self.call("GET",path,actor)
    def payment(self, order_id, amount):
        raw = json.dumps({"id": str(uuid.uuid4()), "type":"payment.succeeded",
                          "data":{"order_id":order_id,"amount":amount}}, separators=(",", ":")).encode()
        ts = str(int(time.time()))
        sig = hmac.new(self.secret.encode(), ts.encode() + b"." + raw, hashlib.sha256).hexdigest()
        return self.call("POST","/api/payments/webhook",raw=raw,headers={"X-Signature":f"t={ts},v1={sig}"})

def ok(code): return 200 <= code < 300

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--base-url",default="http://localhost:8080")
    p.add_argument("--riders",type=int,default=100)
    p.add_argument("--orders",type=int,default=300)
    p.add_argument("--seconds",type=float,default=120, help="order arrival window in seconds")
    p.add_argument("--drain-seconds",type=float,default=60,help="additional time for dispatch/delivery")
    p.add_argument("--capacity",type=int,default=2)
    p.add_argument("--secret",default=os.environ.get("WEBHOOK_SECRET","whsec_aiopen_r2_test"))
    p.add_argument("--create-workers",type=int,default=24)
    p.add_argument('--lat',type=float,default=LAT)
    p.add_argument('--lng',type=float,default=LNG)
    args=p.parse_args()
    lat0,lng0=args.lat,args.lng
    if min(args.riders,args.orders,args.capacity,args.create_workers)<=0 or args.seconds<=0:
        p.error("positive counts and duration required")
    if args.riders>1000:
        p.error("rider evaluation hook limit is 1000")
    c=Client(args.base_url,args.secret)
    code,res=c.post("/api/eval/actors",body={"riders":args.riders,"restaurants":min(args.orders,20),"customers":min(args.orders,50),"near":{"lat":lat0,"lng":lng0},"rider_capacity":args.capacity})
    if not ok(code): raise SystemExit(f"provisioning failed: {code} {res}")
    riders,restaurants,customers=res["riders"],res["restaurants"],res["customers"]
    lock=threading.Lock()
    stop=threading.Event()
    created={}; ready={}; assigned={}; delivered=set(); violations=[]; errors=[]
    accepted_times=[]
    foreign_offers=set(); authoritative_delivered=set(); authoritative_assigned=set()
    def failure(stage,code,body):
        with lock: errors.append((stage,code,str(body)[:180]))
    def create(i):
        restaurant=restaurants[i%len(restaurants)]; customer=customers[i%len(customers)]
        pickup={"lat":lat0+random.uniform(-.002,.002),"lng":lng0+random.uniform(-.002,.002)}
        dropoff={"lat":lat0+random.uniform(-.012,.012),"lng":lng0+random.uniform(-.012,.012)}
        code,res=c.post("/api/orders",customer,{"restaurant_id":restaurant["id"],"total":125,"pickup":pickup,"dropoff":dropoff},{"Idempotency-Key":str(uuid.uuid4())})
        if not ok(code): failure("create",code,res);return
        oid=res["id"]
        with lock: created[oid]=customer
        code,res=c.payment(oid,125)
        if not ok(code): failure("payment",code,res);return
        for state in ("ACCEPTED","READY"):
            code,res=c.post(f"/api/orders/{oid}/status",restaurant,{"status":state})
            if not ok(code): failure(state,code,res);return
        with lock: ready[oid]=time.monotonic()
    def ride(rider):
        rid=rider["id"]
        active={}
        next_ping=0.0
        # All riders converge around the same city but follow distinct circular routes.
        phase=random.random()*math.tau
        while not stop.is_set():
            now=time.monotonic()
            if now>=next_ping:
                lat=lat0+.006*math.sin(now/30+phase)
                lng=lng0+.006*math.cos(now/30+phase)
                code,body=c.post(f"/api/riders/{rid}/location",rider,{"lat":lat,"lng":lng})
                if not ok(code): failure("location",code,body)
                next_ping=now+5
            for oid,when in list(active.items()):
                if now>=when:
                    code,body=c.post(f"/api/orders/{oid}/status",rider,{"status":"DELIVERED"})
                    if ok(code):
                        with lock: delivered.add(oid)
                        active.pop(oid)
                    else: failure("DELIVERED",code,body)
            if len(active)<rider["capacity"]:
                code,body=c.get(f"/api/riders/{rid}/offers",rider)
                if ok(code):
                    for offer in body.get("offers",[]):
                        if len(active)>=rider["capacity"]: break
                        oid,oid_offer=offer["order_id"],offer["offer_id"]
                        with lock:
                            if oid not in created:
                                foreign_offers.add(oid)
                                continue
                        if oid in active: continue
                        code,result=c.post(f"/api/riders/{rid}/offers/{oid_offer}/accept",rider,{})
                        if not ok(code):
                            # Conflict/expiry is expected under concurrency, not a transport failure.
                            if code not in (400,404,409,410,422): failure("accept",code,result)
                            continue
                        with lock:
                            previous=assigned.setdefault(oid,rid)
                            if previous!=rid: violations.append(f"order {oid} observed on riders {previous} and {rid}")
                            if oid in ready: accepted_times.append(time.monotonic()-ready[oid])
                        active[oid]=time.monotonic()+5
                        if len(active)>rider["capacity"]:
                            with lock: violations.append(f"rider {rid} over capacity")
                        code,body=c.post(f"/api/orders/{oid}/status",rider,{"status":"PICKED_UP"})
                        if not ok(code): failure("PICKED_UP",code,body)
                else: failure("offers",code,body)
            stop.wait(.6+random.random()*.25)

    started=time.monotonic()
    with ThreadPoolExecutor(max_workers=args.riders) as fleet:
        fleet_jobs=[fleet.submit(ride,r) for r in riders]
        with ThreadPoolExecutor(max_workers=args.create_workers) as creators:
            jobs=[]
            # Schedule evenly during the 120-second window, retaining completed tasks for exception propagation.
            for i in range(args.orders):
                due=started+args.seconds*i/args.orders
                time.sleep(max(0,due-time.monotonic()))
                jobs.append(creators.submit(create,i))
            for job in as_completed(jobs):
                job.result()
        create_elapsed=time.monotonic()-started
        drain_end=time.monotonic()+args.drain_seconds
        while time.monotonic()<drain_end:
            with lock:
                if len(delivered)>=len(ready): break
            time.sleep(1)
        stop.set()
        for job in fleet_jobs: job.result()
    # Verify the final state through GET with customer credentials, independently of accept response.
    def verify(item):
        oid,customer=item
        code,body=c.get(f"/api/orders/{oid}",customer)
        if not ok(code): failure("verify",code,body);return
        observed=body.get("rider_id",body.get("riderId"))
        with lock:
            if observed and str(observed) in {r["id"] for r in riders}: authoritative_assigned.add(oid)
            if body.get("status")=="DELIVERED": authoritative_delivered.add(oid)
            if not observed or oid not in assigned or str(observed)!=assigned[oid]:
                violations.append(f"GET rider differs from accepted rider on {oid}")
            if body.get("status")!="DELIVERED":
                violations.append(f"GET status not DELIVERED on {oid}")
    with ThreadPoolExecutor(max_workers=args.create_workers) as checks:
        list(checks.map(verify,created.items()))
    times=sorted(accepted_times)
    report={"requested_orders":args.orders,"riders":args.riders,"window_seconds":args.seconds,
            "created":len(created),"ready":len(ready),"unique_assignments_observed":len(assigned),
            "delivered":len(delivered),"creation_elapsed_seconds":round(create_elapsed,2),
            "total_elapsed_seconds":round(time.monotonic()-started,2),
            "p95_dispatch_seconds":round(times[min(len(times)-1,math.ceil(.95*len(times))-1)],3) if times else None,
            "authoritative_assigned":len(authoritative_assigned),"authoritative_delivered":len(authoritative_delivered),"foreign_offers_ignored":len(foreign_offers),
            "violations":violations,"error_count":len(errors),"first_errors":errors[:10],"request_metrics":c.report()}
    print(json.dumps(report,indent=2))
    return int(bool(violations or errors or foreign_offers or len(delivered)!=args.orders or len(authoritative_delivered)!=args.orders or len(authoritative_assigned)!=args.orders or create_elapsed>args.seconds+5))
if __name__=="__main__":
    raise SystemExit(main())
