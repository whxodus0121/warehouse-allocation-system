package com.warehouse.product;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

@Service
public class ProductService {

    private final ProductRepository products;

    public ProductService(ProductRepository products) {
        this.products = products;
    }

    public Map<Long, Snapshot> findActiveProducts(List<Long> ids) {
        return products.findAllById(ids).stream().filter(product -> product.getStatus() == Product.Status.ACTIVE)
                .collect(Collectors.toMap(Product::getId,
                        product -> new Snapshot(product.getName(), product.getUnitPrice())));
    }

    public record Snapshot(String name, BigDecimal unitPrice) {
    }
}
