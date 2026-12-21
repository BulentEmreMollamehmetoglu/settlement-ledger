package portfolio.settlement;
import java.util.List;
public final class SettlementDomain {
    private SettlementDomain(){}
    public record Trade(String eventId,String buyer,String seller,String instrument,long quantity,long priceCents){}
    public record Balance(String account,String asset,long units){}
    public record Delta(String account,String asset,long units){}
    public record Journal(String type,String detail){}
    public record BatchView(String id,String status,List<Trade> trades,List<Delta> netObligations,List<Delta> ledger,List<Journal> audit){}
    public record TradeResult(String eventId,boolean replay){}
    public record SettlementResult(String batchId,String status,boolean replay){}
    public record Reconciliation(String batchId,boolean ledgerMatchesNetObligations,boolean cashConserved,boolean securitiesConserved,boolean balancesNonNegative,boolean consistent,List<Delta> expected,List<Delta> actual){}
    public static class Violation extends RuntimeException {
        public final String code; public final int status;
        public Violation(String code,String message,int status){super(message);this.code=code;this.status=status;}
    }
}
