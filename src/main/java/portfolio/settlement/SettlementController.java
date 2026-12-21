package portfolio.settlement;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static portfolio.settlement.SettlementDomain.*;

@RestController
@RequestMapping("/api")
class SettlementController {
    private final SettlementService service;
    SettlementController(SettlementService service){this.service=service;}
    record OpenRequest(String batchId){}
    record SettleRequest(boolean simulateFailureAfterCash){}
    record ErrorBody(String code,String message){}
    @PostMapping("/batches") BatchView open(@RequestBody OpenRequest request){return service.open(request.batchId());}
    @PostMapping("/batches/{id}/trades") TradeResult trade(@PathVariable String id,@RequestBody Trade request){return service.capture(id,request);}
    @PostMapping("/batches/{id}/settle") SettlementResult settle(@PathVariable String id,@RequestBody SettleRequest request){return service.settle(id,request.simulateFailureAfterCash());}
    @GetMapping("/batches/{id}") BatchView batch(@PathVariable String id){return service.batch(id);}
    @GetMapping("/batches/{id}/reconciliation") Reconciliation reconciliation(@PathVariable String id){return service.reconcile(id);}
    @GetMapping("/balances") List<Balance> balances(){return service.balances();}
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class) ResponseEntity<ErrorBody> jsonError(){return ResponseEntity.badRequest().body(new ErrorBody("INVALID_JSON","Use the documented JSON fields and integral quantities/prices."));}
    @ExceptionHandler(Violation.class) ResponseEntity<ErrorBody> domainError(Violation e){return ResponseEntity.status(e.status).body(new ErrorBody(e.code,e.getMessage()));}
}
