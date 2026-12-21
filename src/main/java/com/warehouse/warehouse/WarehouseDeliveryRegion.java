package com.warehouse.warehouse;

import java.math.BigDecimal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "warehouse_delivery_regions")
public class WarehouseDeliveryRegion {

    public enum RegionType {
        PRIMARY, ALTERNATIVE
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private long warehouseId;

    @Column(nullable = false, length = 20)
    private String regionCode;

    @Column(nullable = false, precision = 10, scale = 3)
    private BigDecimal distanceKm;

    @Column(nullable = false)
    private int estimatedMinutes;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private RegionType regionType;

    protected WarehouseDeliveryRegion() {
    }

    public WarehouseDeliveryRegion(long warehouseId, String regionCode, BigDecimal distanceKm,
            int estimatedMinutes, RegionType regionType) {
        this.warehouseId = warehouseId;
        this.regionCode = regionCode;
        this.distanceKm = distanceKm;
        this.estimatedMinutes = estimatedMinutes;
        this.regionType = regionType;
    }

    public Long getId() {
        return id;
    }

    public long getWarehouseId() {
        return warehouseId;
    }

    public String getRegionCode() {
        return regionCode;
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public int getEstimatedMinutes() {
        return estimatedMinutes;
    }

    public RegionType getRegionType() {
        return regionType;
    }
}
