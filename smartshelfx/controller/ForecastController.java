package com.example.smartshelfx.controller;

import com.example.smartshelfx.dto.ApiResponse;
import com.example.smartshelfx.model.Product;
import com.example.smartshelfx.service.AIService;
import com.example.smartshelfx.service.ProductService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/forecast")
@RequiredArgsConstructor
@Slf4j
public class ForecastController {

    private final AIService aiService;

    @Autowired
    private final ProductService  productService;

    @GetMapping("/test")
    public ResponseEntity<ApiResponse<String>> testAIConnection() {
        try {
            Map<String, Object> forecast = aiService.getProductForecast(1L);
            boolean isMock = "mock".equals(forecast.get("confidence"));

            String message = isMock ?
                    "AI service not connected - using mock data" :
                    "✅ AI service connected successfully!";

            return ResponseEntity.ok(ApiResponse.success(message, "Test completed"));
        } catch (Exception e) {
            return ResponseEntity.ok(ApiResponse.error("Test failed: " + e.getMessage(), null));
        }
    }

    @GetMapping("/product/{productId}")
    @PreAuthorize("hasAnyRole('ADMIN', 'MANAGER')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getProductForecast(@PathVariable Long productId) {
        try {
            log.info("📊 Getting AI forecast for product: {}", productId);
            Map<String, Object> forecast = aiService.getProductForecast(productId);

            return ResponseEntity.ok(ApiResponse.success("Forecast generated successfully", forecast));
        } catch (Exception e) {
            log.error("❌ Error in forecast endpoint: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                    .body(ApiResponse.error("Failed to generate forecast", null));
        }
    }
    @GetMapping("/restock-suggestions")
    @PreAuthorize("hasAnyRole('ADMIN', 'MANAGER')")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getRestockSuggestions() {
        try {
            List<Product> products = productService.getAllProducts();
            List<Map<String, Object>> suggestions = new ArrayList<>();

            for (Product product : products) {
                Map<String, Object> forecast = aiService.getProductForecast(product.getId());

                if (forecast.containsKey("forecast")) {
                    List<Map<String, Object>> predictions = (List<Map<String, Object>>) forecast.get("forecast");

                    double next7DaysDemand = predictions.stream()
                            .mapToDouble(p -> ((Number) p.get("predictedDemand")).doubleValue())
                            .sum();

                    double safetyStock = next7DaysDemand * 0.2; // 20% safety buffer
                    double suggestedQuantity = next7DaysDemand + safetyStock - product.getCurrentStock();

                    if (suggestedQuantity > 0) {
                        Map<String, Object> suggestion = new HashMap<>();
                        suggestion.put("productId", product.getId());
                        suggestion.put("productName", product.getName());
                        suggestion.put("currentStock", product.getCurrentStock());
                        suggestion.put("predictedDemand", Math.round(next7DaysDemand));
                        suggestion.put("suggestedQuantity", Math.round(suggestedQuantity));
                        suggestion.put("urgency", product.getCurrentStock() < 5 ? "HIGH" : "MEDIUM");

                        suggestions.add(suggestion);
                    }
                }
            }

            return ResponseEntity.ok(ApiResponse.success("Restock suggestions generated", suggestions));

        } catch (Exception e) {
            log.error("Error generating restock suggestions: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                    .body(ApiResponse.error("Failed to generate suggestions", null));
        }
    }
}