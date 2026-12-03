import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Server {

    private static final int PORT = System.getenv("PORT") != null ? Integer.parseInt(System.getenv("PORT")) : 3000;
    private static final Path SEED_FILE = Path.of("seed-products.json");
    private static final Path PUBLIC_DIR = Files.exists(Path.of("public")) ? Path.of("public") : Path.of(".");
    private static final String ADMIN_EMAIL = "admin@solasta.io";
    private static final String ADMIN_PASSWORD = "SOLASTA_ADMIN_2026";

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/", new CombinedHandler());

        server.start();
        System.out.println("SOLASTA Java Backend running → http://localhost:" + PORT);
    }

    static class CombinedHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod().toUpperCase();

            // 1. CORS Preflight
            if ("OPTIONS".equals(method)) {
                sendCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            try {
                // 2. API Routes
                if (path.startsWith("/api/")) {
                    handleApi(exchange, path, method);
                    return;
                }

                // 3. Static Files
                handleStatic(exchange, path);
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(exchange, 500, "{\"error\":\"" + escapeJson(e.getMessage() != null ? e.getMessage() : "SERVER ERROR") + "\"}");
            }
        }

        private static final Pattern PRODUCT_BY_ID = Pattern.compile("^/api(?:/admin)?/products/(\\d+)$");

        private void handleApi(HttpExchange exchange, String path, String method) throws IOException {
            Matcher m = PRODUCT_BY_ID.matcher(path);
            if (m.matches()) {
                int id = Integer.parseInt(m.group(1));
                if ("PUT".equals(method) || "PATCH".equals(method)) {
                    handleUpdateProduct(exchange, id);
                    return;
                } else if ("DELETE".equals(method)) {
                    handleDeleteProduct(exchange, id);
                    return;
                } else if ("GET".equals(method)) {
                    handleGetProduct(exchange, id);
                    return;
                } else {
                    sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                    return;
                }
            }

            if ("/api/products".equals(path) || "/api/admin/products".equals(path)) {
                if ("GET".equals(method)) {
                    handleGetProducts(exchange);
                } else if ("POST".equals(method)) {
                    handlePostProduct(exchange);
                } else {
                    sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                }
                return;
            }

            if ("/api/admin/data".equals(path)) {
                handleAdminData(exchange);
                return;
            }

            if ("/api/admin/settings".equals(path)) {
                sendJson(exchange, 200, "{\"ok\":true}");
                return;
            }

            switch (path) {
                case "/api/smart-bundle" -> {
                    if ("POST".equals(method)) {
                        handleSmartBundle(exchange);
                    } else {
                        sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                    }
                }
                case "/api/orders" -> {
                    if ("POST".equals(method)) {
                        handleCreateOrder(exchange);
                    } else {
                        sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                    }
                }
                case "/api/orders/track" -> {
                    sendJson(exchange, 200, "[]");
                }
                case "/api/settings" -> {
                    sendJson(exchange, 200, "{\"ticker\":\"● LIVE DROP // DROP_35 // URBAN CODE\",\"headline\":\"Fresh Cuts And Bold Statement Streetwear\"}");
                }
                case "/api/auth/admin" -> {
                    handleAdminLogin(exchange);
                }
                case "/api/auth/login" -> {
                    handleConsumerLogin(exchange);
                }
                case "/api/auth/register" -> {
                    handleRegister(exchange);
                }
                case "/api/me" -> {
                    handleMe(exchange);
                }
                case "/api/contact" -> {
                    String id = "MSG-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
                    sendJson(exchange, 200, "{\"id\":\"" + id + "\"}");
                }
                case "/api/subscribe" -> {
                    sendJson(exchange, 200, "{\"ok\":true}");
                }
                default -> {
                    sendJson(exchange, 404, "{\"error\":\"NOT FOUND\"}");
                }
            }
        }

        private void handleGetProducts(HttpExchange exchange) throws IOException {
            if (!Files.exists(SEED_FILE)) {
                sendJson(exchange, 200, "[]");
                return;
            }
            String rawJson = Files.readString(SEED_FILE, StandardCharsets.UTF_8);
            sendJson(exchange, 200, rawJson);
        }

        private void handlePostProduct(HttpExchange exchange) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> map = SimpleJson.parseObject(body);

            String title = (String) map.getOrDefault("title", map.get("name"));
            if (title == null || title.trim().isEmpty()) {
                sendJson(exchange, 400, "{\"error\":\"PRODUCT TITLE / NAME IS REQUIRED\"}");
                return;
            }

            Object priceObj = map.get("price");
            double price = 0;
            if (priceObj instanceof Number n) {
                price = n.doubleValue();
            } else if (priceObj != null) {
                try { price = Double.parseDouble(priceObj.toString().trim()); }
                catch (NumberFormatException e) {
                    sendJson(exchange, 400, "{\"error\":\"VALID NON-NEGATIVE PRICE REQUIRED\"}");
                    return;
                }
            } else {
                sendJson(exchange, 400, "{\"error\":\"PRICE IS REQUIRED\"}");
                return;
            }

            if (price < 0) {
                sendJson(exchange, 400, "{\"error\":\"VALID NON-NEGATIVE PRICE REQUIRED\"}");
                return;
            }

            String tag = (String) map.getOrDefault("tag", map.getOrDefault("category", "New Arrival"));
            String desc = (String) map.getOrDefault("desc", map.getOrDefault("description", "Archival release street collection."));
            String image = (String) map.getOrDefault("image", "https://images.unsplash.com/photo-1556905055-8f358a7a47b2?auto=format&fit=crop&w=600&q=80");
            int stock = 15;
            Object stockObj = map.get("stock");
            if (stockObj instanceof Number n) stock = n.intValue();
            else if (stockObj != null) {
                try { stock = Integer.parseInt(stockObj.toString().trim()); } catch (Exception ignored) {}
            }

            // Load existing products
            List<Map<String, Object>> products = loadSeedProducts();

            int maxId = 0;
            for (Map<String, Object> p : products) {
                Object idObj = p.get("id");
                if (idObj instanceof Number n) {
                    maxId = Math.max(maxId, n.intValue());
                }
            }
            int newId = maxId + 1;

            Map<String, Object> newProduct = new LinkedHashMap<>();
            newProduct.put("id", newId);
            newProduct.put("title", title);
            newProduct.put("name", title);
            newProduct.put("price", Math.round(price * 100.0) / 100.0);
            newProduct.put("tag", tag);
            newProduct.put("category", tag);
            newProduct.put("stock", Math.max(0, stock));
            newProduct.put("image", image);
            newProduct.put("desc", desc);
            newProduct.put("description", desc);

            products.add(newProduct);

            // Persist back to seed-products.json using Files.writeString
            Files.writeString(SEED_FILE, SimpleJson.formatJson(products), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            // Return HTTP 201 Created
            sendJson(exchange, 201, SimpleJson.formatJson(newProduct));
        }

        private void handleGetProduct(HttpExchange exchange, int id) throws IOException {
            List<Map<String, Object>> products = loadSeedProducts();
            for (Map<String, Object> p : products) {
                Object idObj = p.get("id");
                if ((idObj instanceof Number n && n.intValue() == id) || String.valueOf(id).equals(String.valueOf(idObj))) {
                    sendJson(exchange, 200, SimpleJson.formatJson(p));
                    return;
                }
            }
            sendJson(exchange, 404, "{\"error\":\"PRODUCT NOT FOUND\"}");
        }

        private void handleUpdateProduct(HttpExchange exchange, int id) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> map = SimpleJson.parseObject(body);

            List<Map<String, Object>> products = loadSeedProducts();
            Map<String, Object> target = null;
            for (Map<String, Object> p : products) {
                Object idObj = p.get("id");
                if ((idObj instanceof Number n && n.intValue() == id) || String.valueOf(id).equals(String.valueOf(idObj))) {
                    target = p;
                    break;
                }
            }

            if (target == null) {
                sendJson(exchange, 404, "{\"error\":\"PRODUCT NOT FOUND\"}");
                return;
            }

            if (map.containsKey("title") || map.containsKey("name")) {
                String title = (String) map.getOrDefault("title", map.get("name"));
                if (title != null && !title.trim().isEmpty()) {
                    target.put("title", title.trim());
                    target.put("name", title.trim());
                }
            }

            if (map.containsKey("price")) {
                Object priceObj = map.get("price");
                double price = -1;
                if (priceObj instanceof Number n) {
                    price = n.doubleValue();
                } else if (priceObj != null) {
                    try { price = Double.parseDouble(priceObj.toString().trim()); } catch (Exception ignored) {}
                }
                if (price >= 0) {
                    target.put("price", Math.round(price * 100.0) / 100.0);
                }
            }

            if (map.containsKey("tag") || map.containsKey("category")) {
                String tag = (String) map.getOrDefault("tag", map.get("category"));
                if (tag != null && !tag.trim().isEmpty()) {
                    target.put("tag", tag.trim());
                    target.put("category", tag.trim());
                }
            }

            if (map.containsKey("stock")) {
                Object stockObj = map.get("stock");
                int stock = -1;
                if (stockObj instanceof Number n) {
                    stock = n.intValue();
                } else if (stockObj != null) {
                    try { stock = Integer.parseInt(stockObj.toString().trim()); } catch (Exception ignored) {}
                }
                if (stock >= 0) {
                    target.put("stock", stock);
                }
            }

            if (map.containsKey("image")) {
                String image = (String) map.get("image");
                if (image != null && !image.trim().isEmpty()) {
                    target.put("image", image.trim());
                }
            }

            if (map.containsKey("desc") || map.containsKey("description")) {
                String desc = (String) map.getOrDefault("desc", map.get("description"));
                if (desc != null) {
                    target.put("desc", desc.trim());
                    target.put("description", desc.trim());
                }
            }

            Files.writeString(SEED_FILE, SimpleJson.formatJson(products), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            sendJson(exchange, 200, SimpleJson.formatJson(target));
        }

        private void handleDeleteProduct(HttpExchange exchange, int id) throws IOException {
            List<Map<String, Object>> products = loadSeedProducts();
            boolean removed = products.removeIf(p -> {
                Object idObj = p.get("id");
                return (idObj instanceof Number n && n.intValue() == id) || String.valueOf(id).equals(String.valueOf(idObj));
            });

            if (!removed) {
                sendJson(exchange, 404, "{\"error\":\"PRODUCT NOT FOUND\"}");
                return;
            }

            Files.writeString(SEED_FILE, SimpleJson.formatJson(products), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            sendJson(exchange, 200, "{\"ok\":true,\"message\":\"PRODUCT DELETED FROM DATABASE\"}");
        }

        private void handleAdminData(HttpExchange exchange) throws IOException {
            List<Map<String, Object>> products = loadSeedProducts();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("products", products);
            data.put("orders", new ArrayList<>());
            data.put("users", new ArrayList<>());
            data.put("subscribers", new ArrayList<>());
            data.put("messages", new ArrayList<>());
            sendJson(exchange, 200, SimpleJson.formatJson(data));
        }

        private void handleSmartBundle(HttpExchange exchange) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> req = SimpleJson.parseObject(body);

            String prompt = (String) req.getOrDefault("prompt", req.getOrDefault("query", req.getOrDefault("vibe", "")));
            if (prompt == null) prompt = "";

            Double maxBudget = null;
            Object budgetObj = req.get("maxBudget");
            if (budgetObj instanceof Number n && n.doubleValue() > 0) {
                maxBudget = n.doubleValue();
            } else if (budgetObj != null) {
                try {
                    double b = Double.parseDouble(budgetObj.toString().trim());
                    if (b > 0) maxBudget = b;
                } catch (Exception ignored) {}
            }

            // Extract budget from prompt if not specified
            if (maxBudget == null) {
                Pattern p1 = Pattern.compile("(?:under|below|budget|within|max|less than|around|<|₹|\\$)\\s*₹?\\s*(\\d+(?:\\.\\d+)?)", Pattern.CASE_INSENSITIVE);
                Matcher m1 = p1.matcher(prompt);
                if (m1.find()) {
                    try { maxBudget = Double.parseDouble(m1.group(1)); } catch (Exception ignored) {}
                } else {
                    Pattern p2 = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:rs|inr|₹|\\$)", Pattern.CASE_INSENSITIVE);
                    Matcher m2 = p2.matcher(prompt);
                    if (m2.find()) {
                        try { maxBudget = Double.parseDouble(m2.group(1)); } catch (Exception ignored) {}
                    }
                }
            }

            List<Map<String, Object>> products = loadSeedProducts();
            if (products.isEmpty()) {
                sendJson(exchange, 404, "{\"error\":\"NO PRODUCTS AVAILABLE FOR BUNDLING\"}");
                return;
            }

            // Keyword scoring & semantic boosts
            String lowerPrompt = prompt.toLowerCase();
            String[] tokens = lowerPrompt.replaceAll("[^a-z0-9₹ ]", " ").split("\\s+");
            Set<String> stopWords = Set.of("a", "an", "the", "for", "with", "and", "under", "in", "to", "my", "me", "of", "get", "look", "kit", "vibe", "please", "i", "want", "need", "show", "below");

            boolean isWorkout = lowerPrompt.matches(".*(workout|gym|fitness|active|sport|run|training|exercise|athletic).*");
            boolean isGift = lowerPrompt.matches(".*(gift|present|special|surprise|combo|pack|deal).*");
            boolean isWinter = lowerPrompt.matches(".*(winter|cozy|cold|warm|hoodie|sweatshirt|fleece|heavy|sweater).*");
            boolean isSummer = lowerPrompt.matches(".*(summer|hot|beach|sun|shorts|breeze).*");
            boolean isStreet = lowerPrompt.matches(".*(street|urban|drip|skate|camo|raw|screenprint|vintage|oversized|pants|cargo).*");

            List<ScoredProduct> scoredList = new ArrayList<>();
            for (Map<String, Object> p : products) {
                int score = 10;
                String title = String.valueOf(p.getOrDefault("title", "")).toLowerCase();
                String desc = String.valueOf(p.getOrDefault("desc", "")).toLowerCase();
                String tag = String.valueOf(p.getOrDefault("tag", "")).toLowerCase();
                String full = title + " " + desc + " " + tag;

                for (String t : tokens) {
                    if (t.length() > 1 && !stopWords.contains(t)) {
                        if (title.contains(t)) score += 30;
                        else if (tag.contains(t)) score += 20;
                        else if (full.contains(t)) score += 15;
                    }
                }

                if (isWorkout && full.matches(".*(short|bermuda|fleece|active|mesh|sweat|cotton|tank).*")) score += 25;
                if (isGift && full.matches(".*(sweatshirt|bandana|best seller|print|cap).*")) score += 20;
                if (isWinter && full.matches(".*(sweatshirt|heavy|terry|loopback|fleece|hoodie).*")) score += 30;
                if (isSummer && full.matches(".*(short|bermuda|bandana|cotton|ripstop|tee).*")) score += 30;
                if (isStreet && full.matches(".*(camo|screenprint|oversized|archival|ripstop|cargo|denim|jeans).*")) score += 25;

                Number stockNum = (Number) p.getOrDefault("stock", 0);
                if (stockNum != null && stockNum.intValue() > 0) score += 10;

                scoredList.add(new ScoredProduct(p, score));
            }

            scoredList.sort((a, b) -> Integer.compare(b.score, a.score));

            // Select synergistic combo (2 or 3 items)
            List<Map<String, Object>> bestCombo = null;
            int bestComboScore = -1;

            // Try 3-item combos
            if (scoredList.size() >= 3) {
                for (int i = 0; i < scoredList.size(); i++) {
                    for (int j = i + 1; j < scoredList.size(); j++) {
                        for (int k = j + 1; k < scoredList.size(); k++) {
                            ScoredProduct sp1 = scoredList.get(i), sp2 = scoredList.get(j), sp3 = scoredList.get(k);
                            double total = sp1.price() + sp2.price() + sp3.price();
                            if (maxBudget != null && total > maxBudget) continue;

                            Set<String> tags = new HashSet<>(Arrays.asList(sp1.tag(), sp2.tag(), sp3.tag()));
                            int comboScore = sp1.score + sp2.score + sp3.score + (tags.size() * 15);
                            if (comboScore > bestComboScore) {
                                bestComboScore = comboScore;
                                bestCombo = List.of(sp1.product, sp2.product, sp3.product);
                            }
                        }
                    }
                }
            }

            // Try 2-item combos
            if (scoredList.size() >= 2) {
                for (int i = 0; i < scoredList.size(); i++) {
                    for (int j = i + 1; j < scoredList.size(); j++) {
                        ScoredProduct sp1 = scoredList.get(i), sp2 = scoredList.get(j);
                        double total = sp1.price() + sp2.price();
                        if (maxBudget != null && total > maxBudget) continue;

                        int synergy = !sp1.tag().equalsIgnoreCase(sp2.tag()) ? 25 : 10;
                        int comboScore = sp1.score + sp2.score + synergy;
                        if (comboScore > bestComboScore) {
                            bestComboScore = comboScore;
                            bestCombo = List.of(sp1.product, sp2.product);
                        }
                    }
                }
            }

            // Fallback: single item within budget
            if (bestCombo == null) {
                for (ScoredProduct sp : scoredList) {
                    if (maxBudget == null || sp.price() <= maxBudget) {
                        bestCombo = List.of(sp.product);
                        break;
                    }
                }
            }

            if (bestCombo == null) {
                bestCombo = List.of(scoredList.get(0).product);
            }

            // Calculate pricing and 10% Bundle Combo Discount when 2+ items paired
            double originalPrice = 0;
            for (Map<String, Object> it : bestCombo) {
                originalPrice += ((Number) it.getOrDefault("price", 0)).doubleValue();
            }
            originalPrice = Math.round(originalPrice * 100.0) / 100.0;

            int discountPercent = bestCombo.size() >= 2 ? 10 : 0;
            double discountAmount = Math.round(originalPrice * (discountPercent / 100.0) * 100.0) / 100.0;
            double bundlePrice = Math.round((originalPrice - discountAmount) * 100.0) / 100.0;

            String bundleTitle;
            if (isWorkout) bundleTitle = "SOLASTA // COMPLETE WORKOUT UTILITY DROP";
            else if (isGift) bundleTitle = "SOLASTA // CURATED STREETWEAR GIFT SET" + (maxBudget != null ? " (UNDER ₹" + Math.round(maxBudget) + ")" : "");
            else if (isWinter) bundleTitle = "SOLASTA // HEAVY FLEECE WINTER DRIFT";
            else if (isSummer) bundleTitle = "SOLASTA // SUMMER CITY BREEZE PACK";
            else if (bestCombo.size() >= 2) bundleTitle = "SOLASTA // " + bestCombo.get(0).get("tag").toString().toUpperCase() + " & " + bestCombo.get(1).get("tag").toString().toUpperCase() + " SYNERGY";
            else bundleTitle = "SOLASTA // CURATED VIBE COMBO";

            String vibeSummary = bestCombo.size() >= 2
                    ? "Curated pairing with complementary street silhouettes. 10% Bundle Combo Discount auto-applied!"
                    : "Curated single drop matching '" + escapeJson(prompt) + "' within budget constraints.";

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("bundleTitle", bundleTitle);
            resp.put("vibeSummary", vibeSummary);
            resp.put("items", bestCombo);
            resp.put("itemCount", bestCombo.size());
            resp.put("originalPrice", originalPrice);
            resp.put("bundlePrice", bundlePrice);
            resp.put("discountPercent", discountPercent);
            resp.put("discountAmount", discountAmount);
            resp.put("savings", discountAmount);
            resp.put("maxBudget", maxBudget);

            sendJson(exchange, 200, SimpleJson.formatJson(resp));
        }

        private void handleCreateOrder(HttpExchange exchange) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> req = SimpleJson.parseObject(body);
            String id = "ORD-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("id", id);
            resp.put("customer", req.getOrDefault("name", "Customer"));
            resp.put("email", req.getOrDefault("email", ""));
            resp.put("address", req.getOrDefault("address", ""));
            resp.put("total", 1199.00);
            resp.put("status", "Pending");
            resp.put("date", new Date().toString());
            resp.put("lines", Collections.emptyList());

            sendJson(exchange, 200, SimpleJson.formatJson(resp));
        }

        private void handleAdminLogin(HttpExchange exchange) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> req = SimpleJson.parseObject(body);
            String email = (String) req.get("email");
            String password = (String) req.get("password");

            if (ADMIN_EMAIL.equalsIgnoreCase(email != null ? email.trim() : "") && ADMIN_PASSWORD.equals(password)) {
                sendJson(exchange, 200, "{\"token\":\"admin-token-2026\",\"user\":{\"role\":\"admin\",\"name\":\"ROOT ADMINISTRATOR\",\"email\":\"" + ADMIN_EMAIL + "\"}}");
            } else {
                sendJson(exchange, 401, "{\"error\":\"ACCESS DENIED: INVALID ADMIN CREDENTIALS\"}");
            }
        }

        private void handleConsumerLogin(HttpExchange exchange) throws IOException {
            String body = readBody(exchange);
            Map<String, Object> req = SimpleJson.parseObject(body);
            String email = (String) req.getOrDefault("email", "consumer@solasta.io");
            String name = email.contains("@") ? email.split("@")[0].toUpperCase() : "MEMBER";
            sendJson(exchange, 200, "{\"token\":\"consumer-token\",\"user\":{\"role\":\"consumer\",\"name\":\"" + escapeJson(name) + "\",\"email\":\"" + escapeJson(email) + "\"}}");
        }

        private void handleRegister(HttpExchange exchange) throws IOException {
            handleConsumerLogin(exchange);
        }

        private void handleMe(HttpExchange exchange) throws IOException {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null && auth.contains("admin-token")) {
                sendJson(exchange, 200, "{\"user\":{\"role\":\"admin\",\"name\":\"ROOT ADMINISTRATOR\",\"email\":\"" + ADMIN_EMAIL + "\"}}");
            } else {
                sendJson(exchange, 200, "{\"user\":{\"role\":\"consumer\",\"name\":\"MEMBER\",\"email\":\"consumer@solasta.io\"}}");
            }
        }

        private void handleStatic(HttpExchange exchange, String path) throws IOException {
            Path file;
            if (path.equals("/") || path.equals("/index.html")) {
                Path p1 = Path.of("public", "index.html");
                Path p2 = Path.of("index.html");
                file = Files.exists(p1) ? p1 : p2;
            } else {
                String sub = path.startsWith("/") ? path.substring(1) : path;
                sub = URLDecoder.decode(sub, StandardCharsets.UTF_8);
                Path p1 = PUBLIC_DIR.resolve(sub);
                Path p2 = Path.of(sub);
                if (Files.exists(p1) && !Files.isDirectory(p1)) {
                    file = p1;
                } else if (Files.exists(p2) && !Files.isDirectory(p2)) {
                    file = p2;
                } else {
                    Path idx = Path.of("public", "index.html");
                    file = Files.exists(idx) ? idx : Path.of("index.html");
                }
            }

            if (!Files.exists(file)) {
                sendJson(exchange, 404, "{\"error\":\"File not found\"}");
                return;
            }

            String mime = getMimeType(file.getFileName().toString());
            byte[] bytes = Files.readAllBytes(file);

            sendCorsHeaders(exchange);
            exchange.getResponseHeaders().set("Content-Type", mime);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, bytes.length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private List<Map<String, Object>> loadSeedProducts() {
            if (!Files.exists(SEED_FILE)) return new ArrayList<>();
            try {
                String raw = Files.readString(SEED_FILE, StandardCharsets.UTF_8);
                return SimpleJson.parseArray(raw);
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }

        private static void sendCorsHeaders(HttpExchange exchange) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Requested-With");
        }

        private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
            sendCorsHeaders(exchange);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");

            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusCode, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private static String readBody(HttpExchange exchange) throws IOException {
            try (InputStream is = exchange.getRequestBody()) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        private static String getMimeType(String filename) {
            if (filename.endsWith(".html")) return "text/html; charset=utf-8";
            if (filename.endsWith(".js")) return "application/javascript; charset=utf-8";
            if (filename.endsWith(".css")) return "text/css; charset=utf-8";
            if (filename.endsWith(".json")) return "application/json; charset=utf-8";
            if (filename.endsWith(".png")) return "image/png";
            if (filename.endsWith(".jpg") || filename.endsWith(".jpeg")) return "image/jpeg";
            if (filename.endsWith(".svg")) return "image/svg+xml";
            if (filename.endsWith(".ico")) return "image/x-icon";
            return "application/octet-stream";
        }
    }

    record ScoredProduct(Map<String, Object> product, int score) {
        double price() {
            Object p = product.get("price");
            return p instanceof Number n ? n.doubleValue() : 0.0;
        }
        String tag() {
            return String.valueOf(product.getOrDefault("tag", product.getOrDefault("category", "")));
        }
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    // Lightweight zero-dependency JSON parser & serializer
    static class SimpleJson {
        public static List<Map<String, Object>> parseArray(String json) {
            List<Map<String, Object>> list = new ArrayList<>();
            json = json.trim();
            if (!json.startsWith("[") || !json.endsWith("]")) return list;

            int depth = 0;
            StringBuilder sb = new StringBuilder();
            boolean inString = false;
            boolean escaped = false;

            for (int i = 1; i < json.length() - 1; i++) {
                char c = json.charAt(i);
                if (c == '\\' && inString) {
                    escaped = !escaped;
                    sb.append(c);
                    continue;
                }
                if (c == '"' && !escaped) inString = !inString;
                escaped = false;

                if (!inString) {
                    if (c == '{') depth++;
                    else if (c == '}') depth--;
                    else if (c == ',' && depth == 0) {
                        String itemStr = sb.toString().trim();
                        if (!itemStr.isEmpty()) list.add(parseObject(itemStr));
                        sb.setLength(0);
                        continue;
                    }
                }
                sb.append(c);
            }
            String last = sb.toString().trim();
            if (!last.isEmpty()) list.add(parseObject(last));
            return list;
        }

        public static Map<String, Object> parseObject(String json) {
            Map<String, Object> map = new LinkedHashMap<>();
            json = json.trim();
            if (!json.startsWith("{") || !json.endsWith("}")) return map;

            json = json.substring(1, json.length() - 1).trim();
            if (json.isEmpty()) return map;

            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            List<String> entries = new ArrayList<>();
            StringBuilder sb = new StringBuilder();

            for (int i = 0; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '\\' && inString) {
                    escaped = !escaped;
                    sb.append(c);
                    continue;
                }
                if (c == '"' && !escaped) inString = !inString;
                escaped = false;

                if (!inString) {
                    if (c == '{' || c == '[') depth++;
                    else if (c == '}' || c == ']') depth--;
                    else if (c == ',' && depth == 0) {
                        entries.add(sb.toString().trim());
                        sb.setLength(0);
                        continue;
                    }
                }
                sb.append(c);
            }
            if (sb.length() > 0) entries.add(sb.toString().trim());

            for (String entry : entries) {
                int colon = -1;
                boolean inStr = false;
                for (int i = 0; i < entry.length(); i++) {
                    char c = entry.charAt(i);
                    if (c == '"' && (i == 0 || entry.charAt(i - 1) != '\\')) inStr = !inStr;
                    if (c == ':' && !inStr) { colon = i; break; }
                }
                if (colon == -1) continue;

                String key = entry.substring(0, colon).trim();
                if (key.startsWith("\"") && key.endsWith("\"")) key = key.substring(1, key.length() - 1);

                String valStr = entry.substring(colon + 1).trim();
                map.put(key, parseValue(valStr));
            }
            return map;
        }

        private static Object parseValue(String val) {
            if (val.startsWith("\"") && val.endsWith("\"")) {
                return val.substring(1, val.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n");
            }
            if ("true".equalsIgnoreCase(val)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(val)) return Boolean.FALSE;
            if ("null".equalsIgnoreCase(val)) return null;
            if (val.startsWith("[") && val.endsWith("]")) return parseArray(val);
            if (val.startsWith("{") && val.endsWith("}")) return parseObject(val);

            try {
                if (val.contains(".")) return Double.parseDouble(val);
                return Long.parseLong(val);
            } catch (Exception e) {
                return val;
            }
        }

        public static String formatJson(Object obj) {
            return formatJsonIndent(obj, 0);
        }

        private static String formatJsonIndent(Object obj, int indent) {
            String pad = "  ".repeat(indent);
            String nextPad = "  ".repeat(indent + 1);

            if (obj == null) return "null";
            if (obj instanceof String s) return "\"" + escapeJson(s) + "\"";
            if (obj instanceof Number || obj instanceof Boolean) return obj.toString();

            if (obj instanceof List<?> list) {
                if (list.isEmpty()) return "[]";
                StringBuilder sb = new StringBuilder("[\n");
                for (int i = 0; i < list.size(); i++) {
                    sb.append(nextPad).append(formatJsonIndent(list.get(i), indent + 1));
                    if (i < list.size() - 1) sb.append(",");
                    sb.append("\n");
                }
                sb.append(pad).append("]");
                return sb.toString();
            }

            if (obj instanceof Map<?, ?> map) {
                if (map.isEmpty()) return "{}";
                StringBuilder sb = new StringBuilder("{\n");
                int i = 0;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    sb.append(nextPad).append("\"").append(escapeJson(String.valueOf(e.getKey()))).append("\": ");
                    sb.append(formatJsonIndent(e.getValue(), indent + 1));
                    if (i < map.size() - 1) sb.append(",");
                    sb.append("\n");
                    i++;
                }
                sb.append(pad).append("}");
                return sb.toString();
            }

            return "\"" + escapeJson(obj.toString()) + "\"";
        }
    }
}

