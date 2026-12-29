package com.xinxi.ecom.cart.web;

import com.xinxi.ecom.cart.cart.AddItemRequest;
import com.xinxi.ecom.cart.cart.CartDto;
import com.xinxi.ecom.cart.cart.CartService;
import com.xinxi.ecom.cart.cart.UpdateItemRequest;
import com.xinxi.ecom.commons.security.CurrentUser;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/cart")
public class CartController {

    private final CartService cartService;

    public CartController(CartService cartService) {
        this.cartService = cartService;
    }

    @GetMapping
    public CartDto getCart() {
        return cartService.getCart(CurrentUser.requiredUserId());
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearCart() {
        cartService.clear(CurrentUser.requiredUserId());
    }

    @PostMapping("/items")
    public CartDto addItem(@Valid @RequestBody AddItemRequest request) {
        return cartService.addItem(CurrentUser.requiredUserId(), request.skuId(), request.quantity());
    }

    @PutMapping("/items/{skuId}")
    public CartDto updateItem(@PathVariable UUID skuId, @Valid @RequestBody UpdateItemRequest request) {
        return cartService.updateItem(CurrentUser.requiredUserId(), skuId, request.quantity());
    }

    @DeleteMapping("/items/{skuId}")
    public CartDto removeItem(@PathVariable UUID skuId) {
        return cartService.removeItem(CurrentUser.requiredUserId(), skuId);
    }
}
