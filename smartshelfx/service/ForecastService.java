package com.example.smartshelfx.service;

import com.example.smartshelfx.dto.ForecastResult;
import com.example.smartshelfx.dto.RestockSuggestion;
import com.example.smartshelfx.model.Forecast;
import com.example.smartshelfx.model.Product;
import com.example.smartshelfx.repository.ForecastRepository;
import com.example.smartshelfx.repository.ProductRepository;
import com.example.smartshelfx.repository.StockTransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class ForecastService {

    private final ForecastRepository forecastRepository;
    private final ProductRepository productRepository;
    private final StockTransactionRepository stockTransactionRepository;
    private final AlertService alertService;
    private final PurchaseOrderService purchaseOrderService;

    // Simple demand forecast entrypoint (mock ML)
    @Transactional
    public ForecastResult generateDemandForecast(Long productId, int days) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new RuntimeException("Product not found"));

        int predictedDemand = calculateMovingAverage(productId, days);
        double confidenceScore = 0.75 + (new Random().nextDouble() * 0.2);

        Forecast forecast = new Forecast();
        forecast.setProduct(product);
        forecast.setForecastDate(LocalDate.now().plusDays(days));
        forecast.setPredictedDemand(predictedDemand);
        forecast.setConfidenceScore(confidenceScore);
        forecast.setForecastPeriodDays(days);
        forecast.setCreatedAt(LocalDateTime.now());

        forecastRepository.save(forecast);

        int suggestedQuantity = calculateRestockQuantity(product, predictedDemand, days);
        int daysOfSupply = calculateDaysOfSupply(product, predictedDemand);
        String riskLevel = calculateRiskLevel(product, predictedDemand, daysOfSupply);

        return ForecastResult.builder()
                .productId(productId)
                .productName(product.getName())
                .sku(product.getSku())
                .currentStock(product.getCurrentStock())
                .predictedDemand(predictedDemand)
                .confidenceScore(confidenceScore)
                .forecastDate(forecast.getForecastDate())
                .recommendedAction(getRecommendedAction(product, predictedDemand))
                .suggestedOrderQuantity(suggestedQuantity)
                .daysOfSupply(daysOfSupply)
                .riskLevel(riskLevel)
                .build();
    }

    public List<RestockSuggestion> getAutoRestockSuggestions() {
        List<RestockSuggestion> suggestions = new ArrayList<>();
        List<Product> lowStockProducts = productRepository.findLowStockProducts();

        for (Product product : lowStockProducts) {
            try {
                ForecastResult forecast = generateDemandForecast(product.getId(), 7);
                int suggestedQuantity = forecast.getSuggestedOrderQuantity();
                String urgency = calculateUrgencyLevel(product, forecast);

                if (suggestedQuantity > 0) {
                    RestockSuggestion s = RestockSuggestion.builder()
                            .productId(product.getId())
                            .productName(product.getName())
                            .sku(product.getSku())
                            .currentStock(product.getCurrentStock())
                            .reorderLevel(product.getReorderLevel())
                            .predictedDemand(forecast.getPredictedDemand())
                            .suggestedQuantity(suggestedQuantity)
                            .urgency(urgency)
                            .vendor(product.getVendor())
                            .estimatedCost(product.getPrice().multiply(BigDecimal.valueOf(suggestedQuantity)))
                            .daysUntilStockout(calculateDaysUntilStockout(product, forecast))
                            .recommendationReason(generateRecommendationReason(product, forecast))
                            .build();

                    suggestions.add(s);

                    if ("HIGH".equals(urgency)) {
                        // create alert for restock suggestion — defined in AlertService
                        try {
                            alertService.createRestockSuggestionAlert(product, suggestedQuantity);
                        } catch (Exception e) {
                            log.warn("Failed to create restock suggestion alert for {}: {}", product.getId(), e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Auto restock suggestion failed for {}: {}", product.getId(), e.getMessage());
            }
        }

        return suggestions;
    }

    // Daily forecast generation (mock)
    @Scheduled(cron = "0 0 2 * * ?")
    public void generateDailyForecasts() {
        log.info("Generating daily demand forecasts...");
        List<Product> activeProducts = productRepository.findAll().stream()
                .filter(Product::getActive)
                .toList();

        for (Product p : activeProducts) {
            try {
                generateDemandForecast(p.getId(), 7);
            } catch (Exception e) {
                log.warn("Forecast generation failed for {}: {}", p.getId(), e.getMessage());
            }
        }
        log.info("Daily forecasts completed");
    }

    @Scheduled(cron = "0 30 2 * * ?")
    public void generateAutoRestockSuggestions() {
        log.info("Generating auto restock suggestions...");
        List<RestockSuggestion> suggestions = getAutoRestockSuggestions();

        for (RestockSuggestion s : suggestions) {
            if ("HIGH".equals(s.getUrgency()) && s.getVendor() != null) {
                try {
                    purchaseOrderService.createPurchaseOrder(
                            s.getProductId(),
                            s.getSuggestedQuantity(),
                            s.getVendor().getId(),
                            null,
                            LocalDate.now().plusDays(7),
                            "Auto-generated based on AI forecast",
                            null
                    );
                    log.info("Auto-created PO for product {}", s.getProductName());
                } catch (Exception e) {
                    log.warn("Auto-create PO failed for {}: {}", s.getProductId(), e.getMessage());
                }
            }
        }

        log.info("Auto-restock suggestions processed: {}", suggestions.size());
    }

    // Helper implementations
    private int calculateMovingAverage(Long productId, int days) {
        List<Object[]> sales = stockTransactionRepository.findSalesBetweenDates(
                LocalDateTime.now().minusDays(days * 2),
                LocalDateTime.now()
        );

        if (sales == null || sales.isEmpty()) {
            return Math.max(1, new Random().nextInt(20) + 5);
        }

        double avg = sales.stream()
                .mapToInt(d -> ((Number) d[1]).intValue())
                .average().orElse(10.0);

        return (int) Math.ceil(avg * days);
    }

    private int calculateRestockQuantity(Product product, int predictedDemand, int days) {
        int leadTimeDemand = (int) Math.ceil(predictedDemand * (product.getLeadTimeDays() / (double) Math.max(1, days)));
        int required = leadTimeDemand + product.getSafetyStock();
        return Math.max(0, required - product.getCurrentStock());
    }

    private String getRecommendedAction(Product product, int predictedDemand) {
        if (product.getCurrentStock() == 0) return "URGENT_RESTOCK";
        if (product.getCurrentStock() <= predictedDemand) return "IMMEDIATE_RESTOCK";
        if (product.getCurrentStock() <= predictedDemand * 1.5) return "PLAN_RESTOCK";
        return "MONITOR";
    }

    private String calculateUrgencyLevel(Product product, ForecastResult forecast) {
        if (forecast.getPredictedDemand() == 0) return "LOW";
        double coverage = (double) product.getCurrentStock() / forecast.getPredictedDemand();
        if (coverage < 0.3) return "HIGH";
        if (coverage < 0.7) return "MEDIUM";
        return "LOW";
    }

    private int calculateDaysOfSupply(Product product, int predictedDemand) {
        if (predictedDemand == 0) return Integer.MAX_VALUE;
        return (int) Math.floor((double) product.getCurrentStock() / predictedDemand * 7);
    }

    private String calculateRiskLevel(Product product, int predictedDemand, int daysOfSupply) {
        if (daysOfSupply <= 2) return "CRITICAL";
        if (daysOfSupply <= 7) return "HIGH";
        if (daysOfSupply <= 14) return "MEDIUM";
        return "LOW";
    }

    private int calculateDaysUntilStockout(Product product, ForecastResult forecast) {
        if (forecast.getPredictedDemand() == 0) return Integer.MAX_VALUE;
        return (int) Math.floor((double) product.getCurrentStock() / forecast.getPredictedDemand() * 7);
    }

    private String generateRecommendationReason(Product product, ForecastResult forecast) {
        if (product.getCurrentStock() == 0) return "Product is out of stock";
        if (forecast.getDaysOfSupply() <= 2) return "Critical stock-level - risk within 2 days";
        if (forecast.getDaysOfSupply() <= 7) return "Low stock - replenish";
        return "Maintain optimal levels";
    }

    public Double getForecastAccuracy() {
        return forecastRepository.findAverageAccuracy();
    }

    public List<Forecast> getStockoutRiskProducts() {
        // repository expects LocalDate
        return forecastRepository.findStockoutRiskProducts(LocalDate.now().plusDays(7));
    }
}
