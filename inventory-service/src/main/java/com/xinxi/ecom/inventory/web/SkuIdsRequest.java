package com.xinxi.ecom.inventory.web;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

public record SkuIdsRequest(@NotEmpty @Size(max = 200) List<UUID> skuIds) {
}
