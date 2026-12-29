package com.xinxi.ecom.inventory.stock;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StockRepository extends JpaRepository<Stock, UUID> {

    /**
     * Locks the rows in SKU order so that concurrent reservations of the same SKUs cannot deadlock.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Stock s where s.skuId in :skuIds order by s.skuId")
    List<Stock> findAllForUpdate(@Param("skuIds") Collection<UUID> skuIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Stock s where s.skuId = :skuId")
    Optional<Stock> findByIdForUpdate(@Param("skuId") UUID skuId);

    /**
     * Admin list: optional SKU id prefix and optional low stock filter.
     *
     * @param prefix       lower case SKU id prefix followed by {@code %}, or null for all SKUs
     * @param lowStockOnly true to keep only rows with {@code availableQty <= threshold}
     */
    @Query("""
            select s from Stock s
            where (:prefix is null or cast(s.skuId as string) like :prefix)
              and (:lowStockOnly = false or s.availableQty <= :threshold)
            """)
    Page<Stock> search(@Param("prefix") String prefix, @Param("lowStockOnly") boolean lowStockOnly,
            @Param("threshold") int threshold, Pageable pageable);
}
