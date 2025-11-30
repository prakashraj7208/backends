package com.example.smartshelfx.service;

import com.example.smartshelfx.model.Alert;
import com.example.smartshelfx.model.Product;
import com.example.smartshelfx.model.Role;
import com.example.smartshelfx.model.User;
import com.example.smartshelfx.repository.AlertRepository;
import com.example.smartshelfx.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class AlertService {

    private final AlertRepository alertRepository;
    private final AIService aiService;
    private final ProductRepository productRepository;
    private final EmailService emailService;
    private final UserService userService;

    // Run every 5 minutes to keep AI alerts fresh
    //@Scheduled(fixedRate = 300000)
    public void generateAIPoweredAlerts() {
        log.info("🤖 Generating AI-powered alerts...");
        try {
            checkAIPredictions();
            checkLowStockWithAI();
        } catch (Exception e) {
            log.error("AI alert generation failed: {}", e.getMessage(), e);
        }
    }

    public void checkAIPredictions() {
        List<Product> products = productRepository.findAll();
        for (Product product : products) {
            try {
                Map<String, Object> forecast = aiService.getProductForecast(product.getId());
                if (forecast == null) continue;
                if (forecast.containsKey("forecast")) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> predictions = (List<Map<String, Object>>) forecast.get("forecast");
                    double next3DaysDemand = predictions.stream()
                            .limit(3)
                            .mapToDouble(p -> ((Number) p.getOrDefault("predictedDemand", 0)).doubleValue())
                            .sum();
                    if (next3DaysDemand > product.getCurrentStock()) {
                        createPredictedStockoutAlert(product, next3DaysDemand);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed AI prediction check for product {}: {}", product.getId(), e.getMessage());
            }
        }
    }

    private void createPredictedStockoutAlert(Product product, double predictedDemand) {
        boolean existing = alertRepository.existsByProductAndTypeAndIsReadFalse(product, Alert.AlertType.PREDICTED_STOCKOUT);
        if (existing) return;

        Alert alert = new Alert();
        alert.setType(Alert.AlertType.PREDICTED_STOCKOUT);
        alert.setTitle("🚨 AI Predicts Stockout: " + product.getName());
        alert.setDescription(String.format("AI predicts demand of %.0f units in next 3 days, but only %d units in stock",
                predictedDemand, product.getCurrentStock()));
        alert.setPriority(Alert.Priority.HIGH);
        alert.setProduct(product);
        alert.setSuggestedAction("Generate purchase order immediately");
        alert.setPredictedShortfall(Math.max(0.0, predictedDemand - product.getCurrentStock()));
        alert.setMessage(alert.getDescription());
        alert.setCreatedAt(LocalDateTime.now());
        alertRepository.save(alert);

        // notify admins
        try {
            sendAIPredictionEmails(product, predictedDemand);
        } catch (Exception e) {
            log.warn("Failed to send AI prediction emails: {}", e.getMessage());
        }

        log.info("Created AI stockout alert for product {}", product.getName());
    }

    public void checkLowStockWithAI() {
        List<Product> lowStockProducts = productRepository.findLowStockProducts();
        for (Product p : lowStockProducts) {
            try {
                Map<String, Object> forecast = aiService.getProductForecast(p.getId());
                String urgency = calculateUrgency(p, forecast);
                createEnhancedLowStockAlert(p, forecast, urgency);
            } catch (Exception e) {
                log.warn("Failed low-stock AI check for {}: {}", p.getId(), e.getMessage());
            }
        }
    }
    public boolean hasActiveLowStockAlert(Product product) {
        return alertRepository.existsByProductAndTypeAndIsReadFalse(
                product,
                Alert.AlertType.LOW_STOCK
        );
    }


    private String calculateUrgency(Product product, Map<String, Object> forecast) {
        if (forecast == null || !forecast.containsKey("forecast")) return "MEDIUM";
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> predictions = (List<Map<String, Object>>) forecast.get("forecast");
        double next2DaysDemand = predictions.stream()
                .limit(2)
                .mapToDouble(p -> ((Number) p.getOrDefault("predictedDemand", 0)).doubleValue())
                .sum();

        if (next2DaysDemand > product.getCurrentStock()) return "CRITICAL";
        if (product.getCurrentStock() <= product.getSafetyStock()) return "HIGH";
        return "MEDIUM";
    }

    private void createEnhancedLowStockAlert(Product product, Map<String, Object> forecast, String urgency) {
        boolean existing = alertRepository.existsByProductAndTypeAndIsReadFalse(product, Alert.AlertType.LOW_STOCK);
        if (existing) return;

        Alert alert = new Alert();
        alert.setType(Alert.AlertType.LOW_STOCK);
        alert.setTitle("📉 Low Stock: " + product.getName());

        String aiInsight = "";
        if (forecast != null && forecast.containsKey("forecast")) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> preds = (List<Map<String, Object>>) forecast.get("forecast");
            double nextWeekDemand = preds.stream().mapToDouble(p -> ((Number) p.getOrDefault("predictedDemand", 0)).doubleValue()).sum();
            aiInsight = String.format(" AI predicts %.0f units needed next week.", nextWeekDemand);
        }

        alert.setDescription(String.format("%s has only %d units left (reorder level: %d).%s",
                product.getName(), product.getCurrentStock(), product.getReorderLevel(), aiInsight));

        switch (urgency) {
            case "CRITICAL":
                alert.setPriority(Alert.Priority.CRITICAL);
                alert.setSuggestedAction("URGENT: Restock immediately - stockout predicted within 2 days");
                break;
            case "HIGH":
                alert.setPriority(Alert.Priority.HIGH);
                alert.setSuggestedAction("Restock soon - low safety stock");
                break;
            default:
                alert.setPriority(Alert.Priority.MEDIUM);
                alert.setSuggestedAction("Consider restocking");
        }

        alert.setProduct(product);
        alert.setMessage(alert.getDescription());
        alert.setExpiresAt(LocalDateTime.now().plusDays(7));
        alert.setActionUrl("/products/" + product.getId());
        alert.setCreatedAt(LocalDateTime.now());

        alertRepository.save(alert);

        // send email notifications (best-effort)
        try {
            sendLowStockAlertEmails(product);
        } catch (Exception e) {
            log.warn("Failed to send low stock emails: {}", e.getMessage());
        }

        log.info("Created enhanced low stock alert for product {}", product.getName());
    }

    // Public method used by InventoryService
    @Transactional
    public void createLowStockAlert(Product product) {
        boolean exists = alertRepository.existsByProductAndTypeAndIsReadFalse(product, Alert.AlertType.LOW_STOCK);
        if (exists) return;

        Alert alert = Alert.createLowStockAlert(product, product.getCurrentStock(), product.getReorderLevel());
        alert.setCreatedAt(LocalDateTime.now());
        alertRepository.save(alert);

        try { sendLowStockAlertEmails(product); } catch (Exception e) { log.warn("Email failed: {}", e.getMessage()); }
    }

    // Public method used by InventoryService
    @Transactional
    public void resolveLowStockAlerts(Product product) {
        // Mark unread low-stock alerts for this product as read
        List<Alert> alerts = alertRepository.findByProductAndTypeOrderByCreatedAtDesc(product, Alert.AlertType.LOW_STOCK);
        for (Alert a : alerts) {
            if (!a.getIsRead()) {
                a.setIsRead(true);
                a.setResolvedAt(LocalDateTime.now());
                alertRepository.save(a);
            }
        }
    }

    // Public method used by ForecastService
    @Transactional
    public void createRestockSuggestionAlert(Product product, Integer suggestedQuantity) {
        boolean exists = alertRepository.existsByProductAndTypeAndIsReadFalse(product, Alert.AlertType.RESTOCK_SUGGESTION);
        if (exists) return;

        Alert alert = new Alert();
        alert.setType(Alert.AlertType.RESTOCK_SUGGESTION);
        alert.setTitle("🔁 Restock Suggestion: " + product.getName());
        alert.setDescription(String.format("Suggested to order %d units for %s (current stock: %d)",
                suggestedQuantity, product.getName(), product.getCurrentStock()));
        alert.setPriority(Alert.Priority.MEDIUM);
        alert.setProduct(product);
        alert.setSuggestedAction("Review suggestion and create PO");
        alert.setCreatedAt(LocalDateTime.now());
        alertRepository.save(alert);

        try {
            List<User> admins = userService.getUsersByRole(Role.ROLE_ADMIN);
            for (User u : admins) {
                emailService.sendRestockSuggestionEmail(u.getEmail(), product.getName(), suggestedQuantity);
            }
        } catch (Exception e) {
            log.warn("Failed to email restock suggestion: {}", e.getMessage());
        }
    }

    public List<Alert> getAllAlerts() {
        return alertRepository.findAll();
    }

    public List<Alert> getUnreadAlerts() {
        return alertRepository.findByIsReadFalseOrderByCreatedAtDesc();
    }

    public List<Alert> getRecentAlerts() {
        LocalDateTime since = LocalDateTime.now().minusDays(7);
        return alertRepository.findRecentAlerts(since);
    }

    public List<Alert> getAlertsByProduct(Long productId) {
        return alertRepository.findByProductIdOrderByCreatedAtDesc(productId);
    }

    @Transactional
    public Alert markAsRead(Long alertId) {
        return alertRepository.findById(alertId).map(a -> {
            a.setIsRead(true);
            a.setResolvedAt(LocalDateTime.now());
            return alertRepository.save(a);
        }).orElse(null);
    }

    @Transactional
    public void markAllAsRead() {
        List<Alert> unread = alertRepository.findByIsReadFalseOrderByCreatedAtDesc();
        unread.forEach(a -> {
            a.setIsRead(true);
            a.setResolvedAt(LocalDateTime.now());
            alertRepository.save(a);
        });
    }

    public long getUnreadAlertCount() {
        return alertRepository.countByIsReadFalse();
    }

    // Email helpers (best-effort, swallow exceptions)
    private void sendLowStockAlertEmails(Product product) {
        try {
            List<User> managers = userService.getUsersByRole(Role.ROLE_MANAGER);
            List<User> admins = userService.getUsersByRole(Role.ROLE_ADMIN);
            Set<User> recipients = new HashSet<>();
            if (managers != null) recipients.addAll(managers);
            if (admins != null) recipients.addAll(admins);

            for (User r : recipients) {
                emailService.sendLowStockAlertEmail(r.getEmail(), product.getName(), product.getCurrentStock(), product.getReorderLevel());
            }
        } catch (Exception e) {
            log.warn("sendLowStockAlertEmails failed: {}", e.getMessage());
        }
    }

    private void sendAIPredictionEmails(Product product, double predictedDemand) {
        try {
            List<User> admins = userService.getUsersByRole(Role.ROLE_ADMIN);
            String recommendation = predictedDemand > product.getCurrentStock() ? "IMMEDIATE RESTOCK REQUIRED" : "MONITOR CLOSELY";
            for (User admin : admins) {
                emailService.sendAIPredictionEmail(admin.getEmail(), product.getName(), predictedDemand, recommendation);
            }
        } catch (Exception e) {
            log.warn("sendAIPredictionEmails failed: {}", e.getMessage());
        }
    }
}
