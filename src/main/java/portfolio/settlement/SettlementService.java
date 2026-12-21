package portfolio.settlement;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import static portfolio.settlement.SettlementDomain.*;

@Service
public class SettlementService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private static final String CASH="USD";
    private record Key(String account,String asset){}
    private static final Comparator<Key> KEY_ORDER=Comparator.comparing(Key::asset).thenComparing(Key::account);
    public SettlementService(JdbcTemplate jdbc,TransactionTemplate tx){this.jdbc=jdbc;this.tx=tx;}
    private void lock(){jdbc.queryForObject("SELECT id FROM gate WHERE id=1 FOR UPDATE",Integer.class);}
    private static Violation fail(String code,String message,int status){return new Violation(code,message,status);}
    private static boolean idOk(String id){return id!=null&&id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}");}
    private static void requireId(String id){if(!idOk(id))throw fail("INVALID_ID","Use a 1-80 character alphanumeric ID (hyphen/underscore allowed).",400);}
    private String state(String id){
        List<String> states=jdbc.query("SELECT state FROM batches WHERE id=?",(rs,n)->rs.getString(1),id);
        if(states.isEmpty())throw fail("BATCH_NOT_FOUND","Settlement batch not found.",404);
        return states.getFirst();
    }
    private void journal(String id,String type,String detail){jdbc.update("INSERT INTO audit(batch_id,kind,detail) VALUES(?,?,?)",id,type,detail);}
    private List<Trade> trades(String id){
        return jdbc.query("SELECT event_id,buyer,seller,instrument,quantity,price_cents FROM trades WHERE batch_id=? ORDER BY event_id",(rs,n)->new Trade(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getLong(5),rs.getLong(6)),id);
    }
    private List<Delta> ledger(String id){
        return jdbc.query("SELECT account_id,asset,units FROM ledger WHERE batch_id=? ORDER BY asset,account_id",(rs,n)->new Delta(rs.getString(1),rs.getString(2),rs.getLong(3)),id);
    }
    private List<Delta> net(List<Trade> trades){
        Map<Key,Long> deltas=new TreeMap<>(KEY_ORDER);
        try {
            for(Trade t:trades){
                long amount=Math.multiplyExact(t.quantity(),t.priceCents());
                add(deltas,new Key(t.buyer(),CASH),-amount);
                add(deltas,new Key(t.seller(),CASH),amount);
                add(deltas,new Key(t.buyer(),t.instrument()),t.quantity());
                add(deltas,new Key(t.seller(),t.instrument()),-t.quantity());
            }
        }catch(ArithmeticException e){throw fail("AMOUNT_OVERFLOW","Net obligation exceeds supported integer range.",409);}
        return deltas.entrySet().stream().filter(e->e.getValue()!=0).map(e->new Delta(e.getKey().account(),e.getKey().asset(),e.getValue())).toList();
    }
    private void add(Map<Key,Long> map,Key k,long units){map.merge(k,units,Math::addExact);}
    private long balance(String account,String asset){
        List<Long> amounts=jdbc.query("SELECT units FROM balances WHERE account_id=? AND asset=?",(rs,n)->rs.getLong(1),account,asset);
        if(amounts.isEmpty())throw fail("UNKNOWN_BALANCE","Unknown synthetic account or instrument.",400);
        return amounts.getFirst();
    }
    private void validate(Trade t){
        if(t==null||!idOk(t.eventId())||t.buyer()==null||t.seller()==null||t.instrument()==null||t.buyer().equals(t.seller())||CASH.equals(t.instrument())||
           t.quantity()<1||t.quantity()>1_000_000||t.priceCents()<1||t.priceCents()>100_000_000)
            throw fail("INVALID_TRADE","Use distinct known buyer and seller, a noncash asset, positive integral quantity and price cents within sample bounds.",400);
        balance(t.buyer(),CASH);balance(t.seller(),CASH);balance(t.buyer(),t.instrument());balance(t.seller(),t.instrument());
    }
    public BatchView open(String id){
        requireId(id);
        return tx.execute(s->{lock();if(jdbc.queryForObject("SELECT COUNT(*) FROM batches WHERE id=?",Long.class,id)==0){
            jdbc.update("INSERT INTO batches VALUES(?,?)",id,"OPEN");journal(id,"OPENED","Synthetic settlement batch opened.");
        }return view(id);});
    }
    public TradeResult capture(String id,Trade t){
        requireId(id);
        return tx.execute(s->{lock();String state=state(id);validate(t);
            record Existing(String batchId,Trade trade){}
            List<Existing> existing=jdbc.query("SELECT batch_id,event_id,buyer,seller,instrument,quantity,price_cents FROM trades WHERE event_id=?",
                (rs,n)->new Existing(rs.getString(1),new Trade(rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getLong(6),rs.getLong(7))),t.eventId());
            if(!existing.isEmpty()){
                Existing e=existing.getFirst();if(e.batchId().equals(id)&&e.trade().equals(t))return new TradeResult(t.eventId(),true);
                throw fail("EVENT_CONFLICT","Event ID already identifies another instruction.",409);
            }
            if(!state.equals("OPEN"))throw fail("BATCH_CLOSED","New trades cannot be captured in a settled batch.",409);
            jdbc.update("INSERT INTO trades VALUES(?,?,?,?,?,?,?)",t.eventId(),id,t.buyer(),t.seller(),t.instrument(),t.quantity(),t.priceCents());
            journal(id,"TRADE_CAPTURED","Captured event "+t.eventId()+".");return new TradeResult(t.eventId(),false);
        });
    }
    public SettlementResult settle(String id,boolean simulateFailureAfterCash){
        requireId(id);
        try{return tx.execute(s->{lock();if(state(id).equals("SETTLED"))return new SettlementResult(id,"SETTLED",true);
            List<Trade> captured=trades(id);if(captured.isEmpty())throw fail("EMPTY_BATCH","Cannot settle an empty batch.",409);
            List<Delta> obligations=net(captured);
            for(Delta d:obligations){
                try{
                    if(Math.addExact(balance(d.account(),d.asset()),d.units())<0)
                        throw fail("INSUFFICIENT_FUNDS_OR_POSITION","Net debit exceeds the available cash or securities balance. No legs have been committed.",409);
                }catch(ArithmeticException e){throw fail("AMOUNT_OVERFLOW","Resulting balance exceeds supported integer range.",409);}
            }
            for(Delta d:obligations)if(CASH.equals(d.asset()))post(id,d);
            if(simulateFailureAfterCash)throw fail("SIMULATED_FAILURE","Injected fault after cash writes, before security writes; transaction rolled back.",503);
            for(Delta d:obligations)if(!CASH.equals(d.asset()))post(id,d);
            jdbc.update("UPDATE batches SET state='SETTLED' WHERE id=?",id);
            journal(id,"SETTLED","Cash and security movements committed together; "+obligations.size()+" net ledger entries.");
            return new SettlementResult(id,"SETTLED",false);
        });}catch(Violation e){
            // The failed transaction has already rolled back. Record failure separately.
            if(Set.of("SIMULATED_FAILURE","INSUFFICIENT_FUNDS_OR_POSITION","AMOUNT_OVERFLOW").contains(e.code)){
                tx.executeWithoutResult(s->{lock();state(id);journal(id,"ATTEMPT_ROLLED_BACK",e.code);});
            }
            throw e;
        }
    }
    private void post(String id, Delta d){
        jdbc.update("UPDATE balances SET units=units+? WHERE account_id=? AND asset=?",d.units(),d.account(),d.asset());
        jdbc.update("INSERT INTO ledger VALUES(?,?,?,?)",id,d.account(),d.asset(),d.units());
    }
    private BatchView view(String id){
        String status=state(id);List<Trade> captured=trades(id);
        List<Journal> audit=jdbc.query("SELECT kind,detail FROM audit WHERE batch_id=? ORDER BY seq",(rs,n)->new Journal(rs.getString(1),rs.getString(2)),id);
        return new BatchView(id,status,captured,net(captured),ledger(id),audit);
    }
    public BatchView batch(String id){requireId(id);return tx.execute(s->{lock();return view(id);});}
    public List<Balance> balances(){return tx.execute(s->{lock();return jdbc.query("SELECT account_id,asset,units FROM balances ORDER BY account_id,asset",(rs,n)->new Balance(rs.getString(1),rs.getString(2),rs.getLong(3)));});}
    public Reconciliation reconcile(String id){
        requireId(id);
        return tx.execute(s->{lock();BatchView view=view(id);List<Delta> actual=view.ledger(),expected=view.status().equals("SETTLED")?view.netObligations():List.of();
            Map<String,java.math.BigInteger> sums=new TreeMap<>();
            for(Delta d:actual)sums.merge(d.asset(),java.math.BigInteger.valueOf(d.units()),java.math.BigInteger::add);
            boolean cash=sums.getOrDefault(CASH,java.math.BigInteger.ZERO).signum()==0;
            boolean securities=sums.entrySet().stream().filter(e->!e.getKey().equals(CASH)).allMatch(e->e.getValue().signum()==0);
            boolean nonnegative=jdbc.queryForObject("SELECT COUNT(*) FROM balances WHERE units<0",Long.class)==0;
            boolean match=expected.equals(actual);
            return new Reconciliation(id,match,cash,securities,nonnegative,match&&cash&&securities&&nonnegative,expected,actual);
        });
    }
}
