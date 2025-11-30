package com.example.smartshelfx.service;

import com.example.smartshelfx.dto.ForecastingRequest;
import com.example.smartshelfx.dto.ForecastingResponse;
import com.example.smartshelfx.model.Product;
import com.example.smartshelfx.repository.ProductRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Slf4j
@Service
public class AIService {

    private final RestTemplate restTemplate = new RestTemplate();
    private final ProductRepository productRepository;

    private final String pythonUrl;

    private final DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    public AIService(
            ProductRepository productRepository,
            @Value("${ai.url:http://localhost:8000}") String pythonUrl
    ) {
        this.productRepository = productRepository;
        this.pythonUrl = pythonUrl.replaceAll("/+$", "");
    }

    // ----------------------------------------------------------
    // DEMAND FORECAST (Java → Python)
    // ----------------------------------------------------------
    public ForecastingResponse getDemandForecast(ForecastingRequest req) {
        try {

            // 1️⃣ Find matching product
            Optional<Product> opt = productRepository.findBySku(req.getProductSku());
            if (opt.isEmpty()) {
                ForecastingResponse err = new ForecastingResponse();
                err.setMessage("Product not found: " + req.getProductSku());
                return err;
            }

            Product product = opt.get();

            // 2️⃣ Create artificial history (fallback)
            List<Map<String, Object>> historyList = new ArrayList<>();

            // Auto-generate last 7 days history
            for (int i = 7; i >= 1; i--) {
                Map<String, Object> h = new HashMap<>();
                h.put("date", LocalDate.now().minusDays(i).format(fmt));
                // Use currentStock or dummy 5
                h.put("quantity", Math.max(1, product.getCurrentStock()));
                historyList.add(h);
            }

            // 3️⃣ Build Python request
            Map<String, Object> payload = new HashMap<>();
            payload.put("productId", product.getId());
            payload.put("history", historyList);
            payload.put("days", 7);

            log.info("Sending forecast payload to Python: {}", payload);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);

            ResponseEntity<Map> response = restTemplate.exchange(
                    pythonUrl + "/predict",
                    HttpMethod.POST,
                    entity,
                    Map.class
            );

            Map<String, Object> py = response.getBody();
            if (py == null) {
                ForecastingResponse err = new ForecastingResponse();
                err.setMessage("Empty response from AI service");
                return err;
            }

            // Extract forecast
            List<Map<String, Object>> forecastList = (List<Map<String, Object>>) py.get("forecast");

            Map<String, Double> predictions = new LinkedHashMap<>();
            for (Map<String, Object> item : forecastList) {
                String date = item.get("date").toString();
                Double demand = Double.parseDouble(item.get("predictedDemand").toString());
                predictions.put(date, demand);
            }

            ForecastingResponse fr = new ForecastingResponse();
            fr.setProductSku(req.getProductSku());
            fr.setProductName(product.getName());
            fr.setPredictions(predictions);
            fr.setAccuracy(Double.parseDouble(py.get("confidence").toString()));

            return fr;

        } catch (HttpStatusCodeException ex) {
            log.error("AI forecasting failed: {} {}", ex.getStatusCode(), ex.getResponseBodyAsString());

            ForecastingResponse err = new ForecastingResponse();
            err.setMessage("AI error: " + ex.getResponseBodyAsString());
            return err;

        } catch (Exception e) {
            log.error("AIService exception: {}", e.getMessage(), e);
            ForecastingResponse err = new ForecastingResponse();
            err.setMessage("AI exception: " + e.getMessage());
            return err;
        }
    }

    // ----------------------------------------------------------
    // RESTOCK RECOMMENDATIONS
    // ----------------------------------------------------------
    public Map<String, Object> getRestockRecommendations() {
        try {
            ResponseEntity<Map> resp =
                    restTemplate.getForEntity(pythonUrl + "/recommendations", Map.class);
            return resp.getBody();
        } catch (Exception e) {
            log.error("AI recommendations failed: {}", e.getMessage());
            return Map.of("error", e.getMessage());
        }

    }

    // ----------------------------------------------------------
// FORECAST BY PRODUCT ID  (Used by ForecastController)
// ----------------------------------------------------------
    public Map<String, Object> getProductForecast(Long productId) {

        Optional<Product> opt = productRepository.findById(productId);
        if (opt.isEmpty()) {
            return Map.of("error", "Product not found");
        }

        Product product = opt.get();

        // Create synthetic history (7 days)
        List<Map<String, Object>> historyList = new ArrayList<>();
        for (int i = 7; i >= 1; i--) {
            historyList.add(Map.of(
                    "date", LocalDate.now().minusDays(i).format(fmt),
                    "quantity", Math.max(1, product.getCurrentStock())
            ));
        }

        // Payload for Python AI service
        Map<String, Object> payload = new HashMap<>();
        payload.put("productId", product.getId());
        payload.put("history", historyList);
        payload.put("days", 7);

        log.info("Sending product forecast payload → Python: {}", payload);

        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);

            ResponseEntity<Map> response = restTemplate.exchange(
                    pythonUrl + "/predict",
                    HttpMethod.POST,
                    entity,
                    Map.class
            );

            Map<String, Object> result = response.getBody();
            if (result == null) {
                return Map.of("error", "Empty AI response");
            }

            return result;

        } catch (HttpStatusCodeException ex) {
            log.error("AIService error {} {}", ex.getStatusCode(), ex.getResponseBodyAsString());
            return Map.of("error", ex.getResponseBodyAsString());
        } catch (Exception e) {
            log.error("AIService exception: {}", e.getMessage());
            return Map.of("error", e.getMessage());
        }
    }

}
