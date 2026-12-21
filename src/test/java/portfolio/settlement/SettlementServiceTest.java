package portfolio.settlement;
import java.util.*;
import java.util.concurrent.*;
import java.net.URI;
import java.net.http.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static portfolio.settlement.SettlementDomain.*;
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class SettlementServiceTest {
 @Autowired SettlementService service;
 @Autowired JdbcTemplate db;
 @LocalServerPort int port;
 @BeforeEach void seed(){
  db.update("DELETE FROM audit");db.update("DELETE FROM ledger");db.update("DELETE FROM trades");db.update("DELETE FROM batches");
  db.update("UPDATE balances SET units=CASE asset WHEN 'USD' THEN 100000 WHEN 'ACME' THEN 10 ELSE 8 END");
 }
 Trade trade(String id,String buyer,String seller,long qty,long price){return new Trade(id,buyer,seller,"ACME",qty,price);}
 long balance(String account,String asset){return service.balances().stream().filter(x->x.account().equals(account)&&x.asset().equals(asset)).findFirst().orElseThrow().units();}
 Violation denied(Runnable r,String code){Violation e=assertThrows(Violation.class,r::run);assertEquals(code,e.code);return e;}
 @Test void openReplayDoesNotDuplicateAudit(){service.open("b1");service.open("b1");assertEquals(1,service.batch("b1").audit().size());assertEquals("OPEN",service.batch("b1").status());}
 @Test void capturedEventIsIdempotentAndConflictIsRejected(){service.open("b1");Trade t=trade("e1","ALPHA","BETA",2,500);assertFalse(service.capture("b1",t).replay());assertTrue(service.capture("b1",t).replay());denied(()->service.capture("b1",trade("e1","ALPHA","BETA",3,500)),"EVENT_CONFLICT");assertEquals(1,service.batch("b1").trades().size());}
 @Test void duplicateAcrossBatchIsNotNewTrade(){service.open("b1");service.open("b2");Trade t=trade("e1","ALPHA","BETA",2,500);service.capture("b1",t);denied(()->service.capture("b2",t),"EVENT_CONFLICT");assertTrue(service.batch("b2").trades().isEmpty());}
 @Test void rejectsInvalidQuantityAndSelfTrade(){service.open("b1");denied(()->service.capture("b1",trade("one","ALPHA","BETA",0,500)),"INVALID_TRADE");denied(()->service.capture("b1",trade("two","ALPHA","ALPHA",1,500)),"INVALID_TRADE");assertTrue(service.batch("b1").trades().isEmpty());}
 @Test void rejectsUnknownAccountOrAsset(){service.open("b1");denied(()->service.capture("b1",trade("one","UNKNOWN","BETA",1,500)),"UNKNOWN_BALANCE");denied(()->service.capture("b1",new Trade("two","ALPHA","BETA","MISSING",1,500)),"UNKNOWN_BALANCE");}
 @Test void opposingTradesSettleNetNotGross(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",8,8000));service.capture("b1",trade("b","BETA","ALPHA",6,8000));BatchView open=service.batch("b1");assertEquals(4,open.netObligations().size());assertTrue(open.ledger().isEmpty());assertEquals("SETTLED",service.settle("b1",false).status());assertEquals(12,balance("ALPHA","ACME"));assertEquals(8,balance("BETA","ACME"));assertEquals(84000,balance("ALPHA","USD"));assertEquals(116000,balance("BETA","USD"));assertEquals(open.netObligations(),service.batch("b1").ledger());}
 @Test void cashAndSharesRollbackAfterInjectedFaultThenRetry(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",3,600));denied(()->service.settle("b1",true),"SIMULATED_FAILURE");assertEquals(100000,balance("ALPHA","USD"));assertEquals(100000,balance("BETA","USD"));assertEquals(10,balance("ALPHA","ACME"));assertTrue(service.batch("b1").ledger().isEmpty());assertEquals("OPEN",service.batch("b1").status());assertTrue(service.batch("b1").audit().stream().anyMatch(x->x.type().equals("ATTEMPT_ROLLED_BACK")));service.settle("b1",false);assertEquals(98200,balance("ALPHA","USD"));assertEquals(13,balance("ALPHA","ACME"));assertTrue(service.reconcile("b1").consistent());}
 @Test void insufficientSecuritiesLeavesBothLegsUnchanged(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",11,500));denied(()->service.settle("b1",false),"INSUFFICIENT_FUNDS_OR_POSITION");assertEquals(100000,balance("ALPHA","USD"));assertEquals(10,balance("BETA","ACME"));assertTrue(service.batch("b1").ledger().isEmpty());}
 @Test void insufficientCashLeavesBothLegsUnchanged(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",2,90000));denied(()->service.settle("b1",false),"INSUFFICIENT_FUNDS_OR_POSITION");assertEquals(100000,balance("ALPHA","USD"));assertEquals(10,balance("ALPHA","ACME"));}
 @Test void settlementReplayDoesNotDoublePostAndClosedBatchRejectsNewEvent(){service.open("b1");Trade t=trade("a","ALPHA","BETA",2,100);service.capture("b1",t);assertFalse(service.settle("b1",false).replay());assertTrue(service.settle("b1",false).replay());assertTrue(service.capture("b1",t).replay());denied(()->service.capture("b1",trade("b","ALPHA","BETA",1,100)),"BATCH_CLOSED");assertEquals(99800,balance("ALPHA","USD"));assertEquals(4,service.batch("b1").ledger().size());}
 @Test void zeroNetBatchHasNoLedgerButIsSettled(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",2,100));service.capture("b1",trade("b","BETA","ALPHA",2,100));service.settle("b1",false);assertTrue(service.batch("b1").ledger().isEmpty());assertTrue(service.reconcile("b1").consistent());}
 @Test void missingAndEmptyBatchCannotSettle(){denied(()->service.settle("missing",false),"BATCH_NOT_FOUND");service.open("b1");denied(()->service.settle("b1",false),"EMPTY_BATCH");}
 @Test void reconciliationIndependentlyDetectsLedgerTampering(){service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",1,100));service.settle("b1",false);assertTrue(service.reconcile("b1").consistent());db.update("UPDATE ledger SET units=units+1 WHERE batch_id='b1' AND account_id='ALPHA' AND asset='USD'");Reconciliation r=service.reconcile("b1");assertFalse(r.ledgerMatchesNetObligations());assertFalse(r.cashConserved());assertFalse(r.consistent());}
 @Test void concurrentSameBatchSettlesOnce() throws Exception {service.open("b1");service.capture("b1",trade("a","ALPHA","BETA",2,100));try(var executor=Executors.newFixedThreadPool(2)){CountDownLatch start=new CountDownLatch(1);Callable<SettlementResult> c=()->{start.await();return service.settle("b1",false);};Future<SettlementResult> f=executor.submit(c),g=executor.submit(c);start.countDown();assertNotEquals(f.get(10,TimeUnit.SECONDS).replay(),g.get(10,TimeUnit.SECONDS).replay());assertEquals(99800,balance("ALPHA","USD"));}}
 @Test void competingBatchesCannotOverspend() throws Exception {for(String b:List.of("b1","b2")){service.open(b);service.capture(b,trade("t-"+b,"ALPHA","BETA",6,10000));}try(var executor=Executors.newFixedThreadPool(2)){CountDownLatch start=new CountDownLatch(1);Callable<String> a=()->{start.await();try{return service.settle("b1",false).status();}catch(Violation e){return e.code;}};Callable<String> b=()->{start.await();try{return service.settle("b2",false).status();}catch(Violation e){return e.code;}};Future<String> x=executor.submit(a),y=executor.submit(b);start.countDown();assertEquals(Set.of("SETTLED","INSUFFICIENT_FUNDS_OR_POSITION"),Set.of(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS)));assertEquals(40000,balance("ALPHA","USD"));assertEquals(4,balance("BETA","ACME"));}}

 @Test void realHttpApiExposesErrorAndRecovery() throws Exception {
  HttpClient http=HttpClient.newHttpClient();String base="http://127.0.0.1:"+port;
  java.util.function.BiFunction<String,String,HttpRequest> post=(path,body)->HttpRequest.newBuilder(URI.create(base+path)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
  assertEquals(200,http.send(post.apply("/api/batches","{\"batchId\":\"http1\"}"),HttpResponse.BodyHandlers.ofString()).statusCode());
  String trade="{\"eventId\":\"http-a\",\"buyer\":\"ALPHA\",\"seller\":\"BETA\",\"instrument\":\"ACME\",\"quantity\":2,\"priceCents\":500}";
  assertEquals(200,http.send(post.apply("/api/batches/http1/trades",trade),HttpResponse.BodyHandlers.ofString()).statusCode());
  var fault=http.send(post.apply("/api/batches/http1/settle","{\"simulateFailureAfterCash\":true}"),HttpResponse.BodyHandlers.ofString());
  assertEquals(503,fault.statusCode());assertTrue(fault.body().contains("SIMULATED_FAILURE"));
  assertEquals(100000,balance("ALPHA","USD"));
  var recovery=http.send(post.apply("/api/batches/http1/settle","{\"simulateFailureAfterCash\":false}"),HttpResponse.BodyHandlers.ofString());
  assertEquals(200,recovery.statusCode());assertTrue(recovery.body().contains("SETTLED"));
  var reconcile=http.send(HttpRequest.newBuilder(URI.create(base+"/api/batches/http1/reconciliation")).GET().build(),HttpResponse.BodyHandlers.ofString());
  assertTrue(reconcile.body().contains("\"consistent\":true"));
  var ui=http.send(HttpRequest.newBuilder(URI.create(base+"/")).GET().build(),HttpResponse.BodyHandlers.ofString());
  assertEquals(200,ui.statusCode());assertTrue(ui.body().contains("Settlement Ledger"));
 }

 @Test void fractionalUnitsAreNotCoercedIntoIntegerTrade() throws Exception {
  service.open("fractional");
  String body="{\"eventId\":\"frac\",\"buyer\":\"ALPHA\",\"seller\":\"BETA\",\"instrument\":\"ACME\",\"quantity\":1.5,\"priceCents\":500}";
  var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/batches/fractional/trades")).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
  assertEquals(400,HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString()).statusCode());
  assertTrue(service.batch("fractional").trades().isEmpty());
 }
}
