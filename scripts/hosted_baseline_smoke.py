#!/usr/bin/env python3
"""Non-destructive HTTP checks with synthetic evaluation actors in an isolated city."""
import argparse, hashlib, hmac, json, time, uuid, urllib.request
from hosted_baseline import Client, ok

def require(result, predicate, name):
    code, data = result
    if not predicate(code, data):
        raise AssertionError(f"{name}: HTTP {code}; {str(data)[:180]}")
    print("PASS", name, flush=True)
    return data

def pass_ok(code,data): return ok(code)
def reject(code,data): return 400 <= code < 500

def main():
    a=argparse.ArgumentParser()
    a.add_argument('--base-url',required=True)
    a.add_argument('--secret',default='whsec_aiopen_r2_test')
    a.add_argument('--require-model',action='store_true')
    a.add_argument('--lat',type=float,default=12.9716)
    a.add_argument('--lng',type=float,default=77.5946)
    args=a.parse_args()
    c=Client(args.base_url,args.secret)
    LAT,LNG=args.lat,args.lng # distant from simulator population
    start=time.monotonic()
    with urllib.request.urlopen(args.base_url.rstrip('/')+'/docs',timeout=60) as r: assert r.status==200
    print('PASS /docs',flush=True)
    f=require(c.post('/api/eval/actors',body={'riders':2,'restaurants':1,'customers':2,'near':{'lat':LAT,'lng':LNG},'rider_capacity':1}),pass_ok,'M1 exact actor hook')
    r1,r2=f['riders']; restaurant=f['restaurants'][0]; buyer,other=f['customers']
    payload={'restaurant_id':restaurant['id'],'total':125,'pickup':{'lat':LAT,'lng':LNG},'dropoff':{'lat':LAT+.003,'lng':LNG+.003}}
    key=str(uuid.uuid4()); headers={'Idempotency-Key':key}
    require(c.post('/api/orders',body=payload,headers=headers),lambda code,d:code==401,'M1 JWT required')
    order=require(c.post('/api/orders',buyer,payload,headers),pass_ok,'M2 create order')
    oid=order['id']; assert order['status']=='PLACED' and order['total']==125
    require(c.post('/api/orders',buyer,payload,headers),lambda code,d:ok(code) and d['id']==oid,'M2 idempotent replay')
    require(c.post('/api/orders',buyer,{**payload,'total':126},headers),reject,'M2 conflicting idempotency')
    require(c.get('/api/orders/'+oid,other),reject,'M1 order ownership')
    def status(actor,state,orderid=oid):return c.post('/api/orders/'+orderid+'/status',actor,{'status':state})
    require(status(restaurant,'ACCEPTED'),reject,'M6 unpaid order blocked')
    raw=json.dumps({'id':str(uuid.uuid4()),'type':'payment.succeeded','data':{'order_id':oid,'amount':125}},separators=(',',':')).encode()
    def webhook(ts,signed):
        sig=hmac.new(args.secret.encode(),str(ts).encode()+b'.'+raw,hashlib.sha256).hexdigest() if signed else '0'*64
        return c.call('POST','/api/payments/webhook',raw=raw,headers={'X-Signature':f't={ts},v1={sig}'})
    now=int(time.time())
    require(webhook(now,False),reject,'M6 forged signature')
    require(webhook(now-3600,True),reject,'M6 stale signature')
    require(webhook(now,True),pass_ok,'M6 genuine payment')
    require(webhook(now,True),lambda code,d:(ok(code) and d.get('duplicate') is True) or code==409,'M6 replay no effect')
    require(status(restaurant,'ACCEPTED'),pass_ok,'M2 legal acceptance')
    require(c.post('/api/riders/'+r1['id']+'/location',r2,{'lat':LAT,'lng':LNG}),reject,'M1 rider ownership')
    require(c.post('/api/riders/'+r1['id']+'/location',r1,{'lat':999,'lng':LNG}),reject,'M3 invalid location')
    for rider,offset in ((r1,0),(r2,.01)):
        require(c.post('/api/riders/'+rider['id']+'/location',rider,{'lat':LAT+offset,'lng':LNG}),pass_ok,'M3 location ingestion')
    ready_at=time.monotonic()
    require(status(restaurant,'READY'),pass_ok,'M2 READY enqueues dispatch')
    def await_offer(orderid,riders,seconds=60):
        deadline=time.monotonic()+seconds
        while time.monotonic()<deadline:
            for rider in riders:
                code,resp=c.get('/api/riders/'+rider['id']+'/offers',rider)
                if ok(code):
                    for offer in resp['offers']:
                        if offer['order_id']==orderid:return rider,offer['offer_id']
            time.sleep(.2)
        raise TimeoutError('No offer')
    assigned,offer=await_offer(oid,[r1,r2]); assert assigned['id']==r1['id'], 'Nearest rider not selected'
    path='/api/riders/'+assigned['id']+'/offers/'+offer+'/accept'
    require(c.post(path,assigned,{}),pass_ok,'M4 nearest offer accepted')
    print('Dispatch seconds:',round(time.monotonic()-ready_at,3),flush=True)
    require(c.post(path,assigned,{}),pass_ok,'M4 duplicate accept idempotent')
    require(c.get('/api/orders/'+oid,buyer),lambda code,d:ok(code) and d.get('rider_id')==assigned['id'],'M4 single rider assigned')
    req=urllib.request.Request(args.base_url.rstrip('/')+'/api/orders/'+oid+'/track',headers={'Authorization':'Bearer '+buyer['token'],'Accept':'text/event-stream'})
    with urllib.request.urlopen(req,timeout=20) as stream:
        def event():
            while True:
                raw_line=stream.readline()
                if not raw_line: raise EOFError('SSE closed')
                line=raw_line.decode().strip()
                if line.startswith('data:'): return json.loads(line[5:].strip())
        initial=event(); assert initial['status']=='READY' and initial.get('rider_id')==assigned['id']
        print('PASS M5 SSE initial snapshot',flush=True)
        require(status(assigned,'PICKED_UP'),pass_ok,'M2 rider pickup')
        require(c.post('/api/riders/'+assigned['id']+'/location',assigned,{'lat':LAT+.001,'lng':LNG+.001}),pass_ok,'M5 live rider update')
        for i in range(5):
            update=event()
            if update['status']=='PICKED_UP' and update.get('eta_seconds') is not None: break
        else: raise AssertionError('Expected changed SSE snapshot with ETA')
        print('PASS M5 live status and ETA update',flush=True)
    support=require(c.post('/api/support/ask',buyer,{'order_id':oid,'question':'where is my order?'}),lambda code,d:ok(code) and d.get('status')=='PICKED_UP' and d.get('tool_used')=='get_order_status','M7 grounded support tool')
    require(c.post('/api/support/ask',other,{'order_id':oid,'question':'where is my order?'}),reject,'M7 ownership')
    why=require(c.post('/api/support/ask',buyer,{'order_id':oid,'question':'why is it late?'}),lambda code,d:ok(code) and d.get('status')=='PICKED_UP' and d.get('delay_reason') is not None and d.get('tool_used')=='get_order_status','M7 grounded delay classification')
    if args.require_model and not (support.get('model_used') and why.get('model_used')): raise AssertionError('AI provider did not execute a model tool call')
    print('M7 actual_model_used:',support.get('model_used'),why.get('model_used'),flush=True)
    require(status(assigned,'DELIVERED'),pass_ok,'M2 rider delivery')
    require(status(assigned,'PICKED_UP'),reject,'M2 terminal state immutable')
    print('Smoke checks complete in',round(time.monotonic()-start,2),'seconds',flush=True)
if __name__=='__main__': main()
