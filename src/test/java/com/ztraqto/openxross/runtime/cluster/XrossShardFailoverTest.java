package com.ztraqto.openxross.runtime.cluster;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

final class XrossShardFailoverTest {
 @Test void hourlyRenewalSkipsIntermediateHomeWritesAndManualRenewalResetsTheTimer() {
  var db=new XrossStaticShardLeaseManagerTest.InMemoryClient();var io=new Counting(db);var time=new Time();
  var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,10801,2,false,()->true,ids->{},time,time::nano);
  node.configureLeaseRenewal(3600);node.initializeLayout();node.tick();io.reset();
  for(int i=0;i<359;i++){time.advance(10_000);node.tick();}
  assertEquals(0,io.writes.get());assertEquals(0,io.reads.get());assertTrue(node.permits(0));
  time.advance(10_000);node.tick();assertEquals(1,io.writes.get());
  time.advance(1_800_000);io.reset();assertEquals(Set.of(0),node.renewOwnedLeases());
  assertEquals(1,io.writes.get());assertEquals(1,io.reads.get());
  assertEquals(time.millis()+10_801_000,db.read(LEASE0).orElseThrow().payload().path("leaseUntil").asLong());
  io.reset();time.advance(1_800_000);node.tick();assertEquals(0,io.writes.get(),"Manual renewal resets the hourly timer");
  time.advance(1_800_000);node.tick();assertEquals(1,io.writes.get());node.close();
 }

 @Test void manualRenewalNeverStealsForeignOwnershipOrRevivesAnExpiredLocalLease() {
  var db=new XrossStaticShardLeaseManagerTest.InMemoryClient();var io=new Counting(db);var time=new Time();
  var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
  node.initializeLayout();node.tick();var current=db.read(LEASE0).orElseThrow();
  var foreign=(com.fasterxml.jackson.databind.node.ObjectNode)current.payload().deepCopy();
  foreign.put("nodeId","other").put("instanceId","other-incarnation");db.write(LEASE0,foreign,current.revision());io.reset();
  assertEquals(Set.of(),node.renewOwnedLeases());assertEquals(0,io.writes.get());assertFalse(node.permits(0));node.close();
  var db2=new XrossStaticShardLeaseManagerTest.InMemoryClient();var io2=new Counting(db2);var time2=new Time();
  var node2=new XrossShardFailover(io2.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time2,time2::nano);
  node2.initializeLayout();node2.tick();time2.advance(25_000);io2.reset();
  assertEquals(Set.of(),node2.renewOwnedLeases());assertEquals(0,io2.writes.get());assertEquals(0,io2.reads.get());node2.close();
 }

 @Test void manualRenewalDoesNotInterruptDrainingAndUnavailableCoordinatorFails() {
  var db=new XrossStaticShardLeaseManagerTest.InMemoryClient();var io=new Counting(db);var time=new Time();
  var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
  var work=new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();node.configureHandback(work,id->true);
  node.initializeLayout();node.tick();work.drain(0);io.reset();
  assertEquals(Set.of(),node.renewOwnedLeases());assertTrue(work.isDraining(0));assertEquals(0,io.writes.get());
  assertThrows(java.util.concurrent.CompletionException.class,()->node.requestLeaseRenewal().join());node.close();
  assertThrows(IllegalStateException.class,node::renewOwnedLeases);
 }

    /** Counts calls and can fail the next write AFTER it commits (lost response). */
    static final class Counting {
        final AtomicInteger reads=new AtomicInteger(), writes=new AtomicInteger();
        final AtomicBoolean loseNextWriteResponse=new AtomicBoolean();
        final com.ztraqto.openxross.api.database.XrossDbClient client;
        Counting(XrossStaticShardLeaseManagerTest.InMemoryClient db){
            client=(com.ztraqto.openxross.api.database.XrossDbClient)java.lang.reflect.Proxy.newProxyInstance(Counting.class.getClassLoader(),
                new Class<?>[]{com.ztraqto.openxross.api.database.XrossDbClient.class},(p,m,args)->{
                    if(m.getName().equals("read")) reads.incrementAndGet();
                    if(m.getName().equals("write")) writes.incrementAndGet();
                    Object value;
                    try { value=m.invoke(db,args); }
                    catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
                    if(m.getName().equals("write") && loseNextWriteResponse.compareAndSet(true,false))
                        throw new IllegalStateException("gateway timeout after commit");
                    return value;
                });
        }
        void reset(){reads.set(0);writes.set(0);}
    }
    private static final com.ztraqto.openxross.api.database.XrossDbKey LEASE0=
            new com.ztraqto.openxross.api.database.XrossDbKey("xross-cluster","test--static-shard-leases","123456789:2:0");

    @Test void steadyOwnedShardRenewsWithOneChainedCasAndNoRead() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
        var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
        node.initializeLayout();node.tick();
        for(int i=0;i<5;i++){
            io.reset();time.advance(10_000);node.tick();
            assertEquals(0,io.reads.get(),"Steady home renewal is proven by CAS on our own last revision");
            assertEquals(1,io.writes.get());
        }
        assertEquals(Set.of(0),node.ownedShardIds());
        var row=db.read(LEASE0).orElseThrow().payload();
        assertEquals("a",row.path("nodeId").asText());
        assertEquals(time.millis()+45_000,row.path("leaseUntil").asLong(),"Every chained renewal extends the shared lease");
        node.close();
    }

    @Test void foreignWriteMakesChainedCasFailAndVerifiedReadDropsTheShard() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
        var events=new ArrayList<Set<Integer>>();
        var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,events::add,time,time::nano);
        node.initializeLayout();node.tick();time.advance(10_000);node.tick();
        var current=db.read(LEASE0).orElseThrow();
        var foreign=(com.fasterxml.jackson.databind.node.ObjectNode)current.payload().deepCopy();
        foreign.put("nodeId","intruder").put("instanceId","other-incarnation");
        db.write(LEASE0,foreign,current.revision());
        io.reset();time.advance(10_000);node.tick();
        assertEquals(1,io.reads.get(),"CAS conflict falls back to the ownership read in the same heartbeat");
        assertEquals(1,io.writes.get(),"Only the failed chained CAS; never overwrite a foreign incarnation");
        assertEquals(Set.of(),node.ownedShardIds());
        assertEquals("other-incarnation",db.read(LEASE0).orElseThrow().payload().path("instanceId").asText());
        assertEquals(List.of(Set.of(0),Set.of()),events);
        node.close();
    }

    @Test void benignRevisionBumpStillRenewsAfterVerification() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
        var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
        node.initializeLayout();node.tick();
        var current=db.read(LEASE0).orElseThrow();
        db.write(LEASE0,current.payload(),current.revision()); // same claim rewritten (revision moves)
        io.reset();time.advance(10_000);node.tick();
        assertEquals(1,io.reads.get());assertEquals(2,io.writes.get());
        assertEquals(Set.of(0),node.ownedShardIds());
        io.reset();time.advance(10_000);node.tick();
        assertEquals(0,io.reads.get(),"Chain resumes from the verified write");
        node.close();
    }

    @Test void lostWriteResponseForcesReadOnNextHeartbeatAndKeepsOwnership() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
        var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
        node.initializeLayout();node.tick();
        io.loseNextWriteResponse.set(true);time.advance(10_000);
        assertThrows(IllegalStateException.class,node::tick);
        assertEquals(Set.of(0),node.ownedShardIds(),"Local safe deadline still covers the shard");
        io.reset();time.advance(10_000);node.tick();
        assertEquals(1,io.reads.get(),"Unknown outcome is never chained; ownership is re-read");
        assertEquals(1,io.writes.get());assertEquals(Set.of(0),node.ownedShardIds());
        node.close();
    }

    @Test void expiredLocalLeaseIsNeverRenewedByChainedCas() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
        var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
        node.initializeLayout();node.tick();
        long revision=db.read(LEASE0).orElseThrow().revision();
        time.advance(25_000);node.expire();assertEquals(Set.of(),node.ownedShardIds());
        io.reset();node.tick();
        assertEquals(revision,db.read(LEASE0).orElseThrow().revision(),"A fenced shard is not renewed or re-claimed while its old lease is live");
        assertEquals(Set.of(),node.ownedShardIds());
        node.close();
    }

    @Test void rollbackPropertyRestoresReadBeforeEveryRenewal() {
        System.setProperty("openxross.failover.readBeforeRenew","true");
        try {
            var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time(); var io=new Counting(db);
            var node=new XrossShardFailover(io.client,"test","a","123456789",2,Set.of(0),10,45,2,false,()->true,ids->{},time,time::nano);
            node.initializeLayout();node.tick();
            io.reset();time.advance(10_000);node.tick();
            assertEquals(1,io.reads.get(),"Legacy read+CAS heartbeat");assertEquals(1,io.writes.get());
            node.close();
        } finally { System.clearProperty("openxross.failover.readBeforeRenew"); }
    }

    @Test void asynchronousDiscordStopMustReserveTheReturningHomeBeforeVirtualReacquisition() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time();
        var original=node(db,time,"a",0,false,2,new AtomicBoolean(true),new ArrayList<>());
        var remote=node(db,time,"b",1,true,2,new AtomicBoolean(true),new ArrayList<>());
        var stopped=new AtomicBoolean(false);
        remote.configureHandback(new com.ztraqto.openxross.api.shard.XrossShardWorkTracker(),id->stopped.get());
        original.tick();remote.tick();time.advance(20_000);remote.tick();time.advance(20_000);remote.tick();original.expire();time.advance(6_000);remote.tick();
        var home=node(db,time,"a",0,false,2,new AtomicBoolean(true),new ArrayList<>());
        for(int i=0;i<6;i++){home.tick();remote.tick();time.advance(10_000);}
        assertFalse(remote.permits(0));
        stopped.set(true);
        time.advance(50_000);
        var requestKey=new com.ztraqto.openxross.api.database.XrossDbKey("xross-cluster","test--static-shard-leases","123456789:2:return:0");
        var request=db.read(requestKey).orElseThrow();
        var liveReady=(com.fasterxml.jackson.databind.node.ObjectNode)request.payload().deepCopy();
        liveReady.put("expiresAt",time.millis()+25_000);
        db.write(requestKey,liveReady,request.revision()); // home is alive; foreign coordinator runs first
        remote.tick(); // foreign coordinator runs before the home coordinator
        home.tick();
        assertEquals(Set.of(),remote.virtualShardIds(),"Completed asynchronous stop must not re-acquire the vShard");
        assertEquals(Set.of(0),home.ownedShardIds());
        original.close();remote.close();home.close();
    }

    @Test void simultaneousVirtualClaimsHaveExactlyOneWinnerPerShard() throws Exception {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient();var time=new Time();
        var barrier=new java.util.concurrent.CyclicBarrier(2);var reads=new AtomicInteger();
        var proxy=(com.ztraqto.openxross.api.database.XrossDbClient)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{com.ztraqto.openxross.api.database.XrossDbClient.class},(p,m,args)->{
                    try {
                        Object value=m.invoke(db,args);
                        if(m.getName().equals("read") && args[0].toString().contains("123456789:2:0") && reads.incrementAndGet()<=2)
                            barrier.await(2,java.util.concurrent.TimeUnit.SECONDS);
                        return value;
                    } catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
                });
        var b=new XrossShardFailover(proxy,"test","b","123456789",2,Set.of(),10,45,2,true,()->true,ids->{},time,time::nano);
        var c=new XrossShardFailover(proxy,"test","c","123456789",2,Set.of(),10,45,2,true,()->true,ids->{},time,time::nano);
        b.initializeLayout();c.initializeLayout();
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(b::tick);var second=pool.submit(c::tick);
            first.get(3,java.util.concurrent.TimeUnit.SECONDS);second.get(3,java.util.concurrent.TimeUnit.SECONDS);
            var overlap=new HashSet<>(b.ownedShardIds());overlap.retainAll(c.ownedShardIds());assertTrue(overlap.isEmpty());
            var union=new HashSet<>(b.ownedShardIds());union.addAll(c.ownedShardIds());assertEquals(Set.of(0,1),union);
            assertNotEquals(b.permits(0),c.permits(0));
        } finally {pool.shutdownNow();b.close();c.close();}
    }
    @Test void virtualShardDrainsOnlyAfterStableHomeAndWaitsForOldLeaseExpiry() throws Exception {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time();
        var a=node(db,time,"a",0,false,2,new AtomicBoolean(true),new ArrayList<>());
        var events=new ArrayList<Set<Integer>>();
        var b=node(db,time,"b",1,true,2,new AtomicBoolean(true),events);
        var work=new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
        b.configureHandback(work,id->true);
        a.tick();b.tick();time.advance(20_000);b.tick();time.advance(20_000);b.tick();a.expire();time.advance(6_000);b.tick();
        assertEquals(Set.of(0),b.virtualShardIds());
        long oldEpoch = b.sessionEpoch(0);
        var oldJda=(net.dv8tion.jda.api.JDA)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{net.dv8tion.jda.api.JDA.class},(p,m,args)->null);
        var staleConnect=new net.dv8tion.jda.api.utils.SessionController.SessionConnectNode(){
            public boolean isReconnect(){return false;}public net.dv8tion.jda.api.JDA getJDA(){return oldJda;}
            public net.dv8tion.jda.api.JDA.ShardInfo getShardInfo(){return new net.dv8tion.jda.api.JDA.ShardInfo(0,2);}
            public void run(boolean reconnect){throw new AssertionError("Old vShard session revived after reacquisition");}
        };
        var queued=new XrossFailoverSessionController(b).wrap(staleConnect);
        var home=node(db,time,"a",0,false,2,new AtomicBoolean(true),new ArrayList<>());
        var ticket=work.begin(0);
        for(int i=0;i<5;i++){home.tick();b.tick();time.advance(10_000);}
        assertTrue(work.isDraining(0)); assertNull(work.begin(0)); assertEquals(Set.of(0,1),b.ownedShardIds());
        ticket.close();
        for(int i=0;i<3;i++){home.tick();b.tick();time.advance(10_000);}
        assertEquals(Set.of(1),b.ownedShardIds()); assertEquals(Set.of(),home.ownedShardIds());
        // Reservation excludes another eligible node until the home incarnation can claim.
        var c=new XrossShardFailover(db,"test","c","123456789",2,Set.of(),10,45,2,true,()->true,ids->{},time,time::nano);
        c.initializeLayout();
        for(int i=0;i<6;i++){c.tick();assertEquals(Set.of(),c.ownedShardIds());home.tick();b.tick();time.advance(10_000);}
        assertEquals(Set.of(0),home.ownedShardIds());assertEquals(Set.of(1),b.ownedShardIds());
        assertEquals(List.of(Set.of(1),Set.of(0,1),Set.of(1)),events);
        a.close();home.close();c.close();
        for(int i=0;i<12;i++){b.tick();time.advance(10_000);}
        assertEquals(Set.of(0),b.virtualShardIds(),"A completed vShard can serve a later outage");
        assertFalse(b.permits(0,oldEpoch));queued.run(false);b.close();
    }
    @Test void returnIsCancelledWhenHomeDisappearsOrApplicationGuardRefuses() {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time=new Time();
        var a=node(db,time,"a",0,false,2,new AtomicBoolean(true),new ArrayList<>());
        var b=node(db,time,"b",1,true,2,new AtomicBoolean(true),new ArrayList<>());
        var work=new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();work.addGuard(id->false);b.configureHandback(work,id->true);
        a.tick();b.tick();time.advance(20_000);b.tick();time.advance(20_000);b.tick();a.expire();time.advance(6_000);b.tick();
        var memory = new AtomicBoolean(true);
        var home=node(db,time,"a",0,false,2,memory,new ArrayList<>());
        for(int i=0;i<5;i++){home.tick();b.tick();time.advance(10_000);}
        assertTrue(work.isDraining(0));assertEquals(Set.of(0,1),b.ownedShardIds());
        memory.set(false);home.tick();b.tick();assertFalse(work.isDraining(0),"Readiness loss cancels immediately");
        memory.set(true);home.tick();b.tick();assertFalse(work.isDraining(0),"Stability timer must start again");
        for(int i=0;i<4;i++){b.tick();time.advance(10_000);}
        assertFalse(work.isDraining(0));assertEquals(Set.of(0,1),b.ownedShardIds());
        a.close();home.close();b.close();
    }
    @Test void standbyKeepsJvmAliveAndCloseTerminatesCoordinator() throws Exception {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var owner = node(db,time,"owner",1,false,2,new AtomicBoolean(true),new ArrayList<>());
        owner.tick();
        var standby = node(db,time,"standby",1,false,2,new AtomicBoolean(true),new ArrayList<>());
        var published = new java.util.concurrent.CountDownLatch(1);
        var coordinator = new AtomicReference<Thread>();
        standby.publishStatusWith(() -> { coordinator.set(Thread.currentThread()); published.countDown(); });
        try {
            standby.start();
            assertTrue(published.await(2,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(Set.of(),standby.ownedShardIds());
            assertFalse(coordinator.get().isDaemon(),"Standby must survive after launcher main returns");
        } finally { standby.close(); owner.close(); }
        coordinator.get().join(2000);
        assertFalse(coordinator.get().isAlive(),"Closing standby must release its process lifetime thread");
    }
    static final class Time extends Clock {
        volatile long ms = 1_000_000;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(ms); }
        public long millis() { return ms; }
        long nano() { return ms * 1_000_000; }
        void advance(long millis) { ms += millis; }
    }
    private XrossShardFailover node(XrossStaticShardLeaseManagerTest.InMemoryClient db, Time time,
            String id, int preferred, boolean eligible, int capacity, AtomicBoolean memory, List<Set<Integer>> applied) {
        var result = new XrossShardFailover(db, "test", id, "123456789", 2, Set.of(preferred), 10, 45,
                capacity, eligible, memory::get, applied::add, time, time::nano);
        result.initializeLayout(); return result;
    }
    @Test void takesOverOnlyAfterExpiryAndReturningNodeDoesNotSteal() {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var eventsA = new ArrayList<Set<Integer>>(); var eventsB = new ArrayList<Set<Integer>>();
        var a = node(db, time, "a", 0, false, 2, new AtomicBoolean(true), eventsA);
        var b = node(db, time, "b", 1, true, 2, new AtomicBoolean(true), eventsB);
        a.tick(); b.tick();
        assertEquals(Set.of(1), b.ownedShardIds());
        time.advance(20_000); b.tick(); a.expire();
        assertEquals(Set.of(0), a.ownedShardIds());
        time.advance(20_000); b.tick(); a.expire();
        assertEquals(Set.of(), a.ownedShardIds());
        assertEquals(Set.of(1), b.ownedShardIds());
        time.advance(6_000); b.tick();
        assertEquals(Set.of(0, 1), b.ownedShardIds());
        assertEquals(List.of(Set.of(1), Set.of(0,1)), eventsB); // healthy shard never stopped
        var recovered = node(db, time, "a", 0, false, 2, new AtomicBoolean(true), new ArrayList<>());
        recovered.tick(); assertEquals(Set.of(), recovered.ownedShardIds());
        // Old process / same node identity cannot renew a foreign incarnation.
        a.tick(); assertEquals(Set.of(), a.ownedShardIds());
        a.close(); b.close(); recovered.close();
    }
    @Test void excludesUnapprovedFullOrLowMemoryNodesAndAppliesPolicyWithoutRestart() {
        for (int guard : List.of(0,1,2)) {
            var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
            var memory = new AtomicBoolean(guard != 2);
            var b = node(db, time, "b", 1, guard != 0, guard == 1 ? 1 : 2, memory, new ArrayList<>());
            b.tick(); assertEquals(Set.of(1), b.ownedShardIds());
            if (guard == 0) { b.configureTakeover(true, 2); b.tick(); assertEquals(Set.of(0,1), b.ownedShardIds()); }
            if (guard == 2) { memory.set(true); b.tick(); assertEquals(Set.of(0,1), b.ownedShardIds()); }
            b.close();
        }
    }
    @Test void watchdogFencesBeforeSharedLeaseExpiresAndGuardsIdentifyQueue() {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var b = node(db, time, "b", 1, false, 2, new AtomicBoolean(true), new ArrayList<>());
        b.tick(); assertTrue(b.permits(1)); assertTrue(b.reserveIdentify(1));
        assertFalse(b.reserveIdentify(1)); // distributed IDENTIFY spacing
        time.advance(25_000); assertFalse(b.permits(1)); b.expire();
        assertEquals(Set.of(), b.ownedShardIds()); assertFalse(b.reserveIdentify(1));
        b.close();
    }
    @Test void doesNotReplaceExpiredClaimUsingNodeIdAloneOrChangeTotal() {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var b = node(db, time, "same", 1, false, 2, new AtomicBoolean(true), new ArrayList<>());
        b.tick();
        var duplicate = node(db, time, "same", 1, false, 2, new AtomicBoolean(true), new ArrayList<>());
        duplicate.tick(); assertEquals(Set.of(), duplicate.ownedShardIds());
        var wrong = new XrossShardFailover(db, "test", "c", "123456789", 3, Set.of(0), 10, 45,
                3, false, () -> true, ids -> {}, time, time::nano);
        assertThrows(IllegalStateException.class, wrong::initializeLayout);
        b.close(); duplicate.close(); wrong.close();
    }
    @Test void aDeadDiscordShardStopsRenewalAndIsQuarantinedWithoutStoppingItsPeer() {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var healthy = new AtomicBoolean(true); var events = new ArrayList<Set<Integer>>();
        var b = node(db,time,"b",1,true,2,new AtomicBoolean(true),events);
        b.monitorHealth(id -> id == 1 || healthy.get(), 120, 25);
        b.tick(); b.tick(); assertEquals(Set.of(0,1),b.ownedShardIds());
        healthy.set(false); time.advance(10_000); b.tick();
        time.advance(10_000); b.tick(); time.advance(10_000); b.tick();
        time.advance(10_000); b.tick(); assertEquals(Set.of(1),b.ownedShardIds());
        healthy.set(true);
        for(int i=0;i<8;i++){time.advance(10_000);b.tick();}
        assertEquals(Set.of(1),b.ownedShardIds()); // old queue/session cannot revive even after shared expiry
        b.close();
    }
    @Test void independentWatchdogDoesNotWaitForBlockedDbRead() throws Exception {
        var db = new XrossStaticShardLeaseManagerTest.InMemoryClient(); var time = new Time();
        var blocked = new AtomicBoolean(false);
        var entered = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
        var proxy = (com.ztraqto.openxross.api.database.XrossDbClient)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{com.ztraqto.openxross.api.database.XrossDbClient.class}, (p,m,args)->{
                if(blocked.get() && (m.getName().equals("read")||m.getName().equals("write"))){entered.countDown();release.await();}
                try{return m.invoke(db,args);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
            });
        var events = new ArrayList<Set<Integer>>();
        var b = new XrossShardFailover(proxy,"test","b","123456789",2,Set.of(1),10,45,2,false,()->true,events::add,time,time::nano);
        b.initializeLayout(); b.tick(); time.advance(10_000); blocked.set(true);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor(); var future=executor.submit(b::tick);
        try{
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS));
            time.advance(15_000); b.expire(); assertEquals(Set.of(),b.ownedShardIds());
            release.countDown(); future.get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(Set.of(),b.ownedShardIds()); // late DB response cannot reactivate
        }finally{release.countDown();executor.shutdownNow();b.close();}
    }
    @Test void queuedSessionRechecksOwnershipAtExecution() throws Exception {
        var db=new XrossStaticShardLeaseManagerTest.InMemoryClient();var time=new Time();
        var b=node(db,time,"b",1,false,2,new AtomicBoolean(true),new ArrayList<>());b.tick();
        var started=new AtomicInteger();var stopped=new AtomicInteger();
        var jda=(net.dv8tion.jda.api.JDA)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{net.dv8tion.jda.api.JDA.class},
            (p,m,args)->{if(m.getName().equals("shutdownNow"))stopped.incrementAndGet();return null;});
        var connect=new net.dv8tion.jda.api.utils.SessionController.SessionConnectNode(){
            public boolean isReconnect(){return false;} public net.dv8tion.jda.api.JDA getJDA(){return jda;}
            public net.dv8tion.jda.api.JDA.ShardInfo getShardInfo(){return new net.dv8tion.jda.api.JDA.ShardInfo(1,2);}
            public void run(boolean reconnect){started.incrementAndGet();}
        };
        var controller=new XrossFailoverSessionController(b);
        var queued=controller.wrap(connect);time.advance(25_000);b.expire();queued.run(false);
        assertEquals(0,started.get());assertEquals(1,stopped.get());b.close();
    }
}
