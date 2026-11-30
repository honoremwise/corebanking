package rw.corebanking.product;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

/** Products and charges: anyone signed in reads them; finance asks for changes; another finance officer approves. */
@RestController
public class ProductController {

    private final ProductService products;

    public ProductController(ProductService products) {
        this.products = products;
    }

    @GetMapping("/api/products")
    public List<Map<String, Object>> products() {
        return products.products();
    }

    @GetMapping("/api/products/{id}/rates")
    public List<Map<String, Object>> rateHistory(@PathVariable UUID id) {
        return products.rateHistory(id);
    }

    @GetMapping("/api/charges")
    public List<Map<String, Object>> charges() {
        return products.charges();
    }

    @PostMapping("/api/products")
    @PreAuthorize("hasAuthority('product.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> newProduct(@RequestBody ProductService.ProductIn in) {
        return Map.of("approval_id", products.requestProduct(null, in, CurrentStaff.get()));
    }

    @PutMapping("/api/products/{id}")
    @PreAuthorize("hasAuthority('product.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> changeProduct(@PathVariable UUID id, @RequestBody ProductService.ProductIn in) {
        return Map.of("approval_id", products.requestProduct(id, in, CurrentStaff.get()));
    }

    @PostMapping("/api/charges")
    @PreAuthorize("hasAuthority('charge.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> newCharge(@RequestBody ProductService.ChargeIn in) {
        return Map.of("approval_id", products.requestCharge(null, in, CurrentStaff.get()));
    }

    @PutMapping("/api/charges/{id}")
    @PreAuthorize("hasAuthority('charge.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> changeCharge(@PathVariable UUID id, @RequestBody ProductService.ChargeIn in) {
        return Map.of("approval_id", products.requestCharge(id, in, CurrentStaff.get()));
    }
}
