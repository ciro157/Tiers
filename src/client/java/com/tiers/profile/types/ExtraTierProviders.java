package com.tiers.profile.types;

import com.tiers.TiersClient;
import com.tiers.misc.Mode;
import com.tiers.profile.GameMode;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optional tier sources that are not part of the original Tiers API family.
 *
 * Requests are read-only HTTPS GETs. Each source is isolated: an outage or an
 * unsupported response from one website never prevents the other providers
 * or the original MCTiers/PvPTiers/Subtiers profiles from loading.
 */
public final class ExtraTierProviders {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final long PLAYER_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(2);
    private static final ConcurrentHashMap<String, CachedTags> PLAYER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<Component>> PLAYER_REQUESTS = new ConcurrentHashMap<>();

    private record CachedTags(Component tags, long fetchedAt) {
    }

    private static final long MCPVP_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(5);
    private static volatile JsonElement mcpvpCache;
    private static volatile long mcpvpCacheAt;
    private static volatile CompletableFuture<JsonElement> mcpvpInFlight;

    private static final List<String> MINEMEN_KITS = List.of(
            "Spear Mace", "Spear Elytra", "Sword", "Mace", "Axe", "UHC",
            "Crystal", "Bridge", "Disc", "Fireball Mace", "Creeper",
            "Bed Fight", "Fireball Fight", "SMP", "Cart", "Diamond SMP",
            "Netherite Potion", "Diamond Potion", "Custom SMP",
            "Shieldless UHC", "Sumo", "Manhunt", "Spleef", "Mole",
            "Pearl Fight"
    );

    private static volatile boolean pvphqEnabled = true;
    private static volatile boolean mcpvpEnabled = true;
    private static volatile boolean minemenEnabled = true;
    public static boolean isPvphqEnabled() { return pvphqEnabled; }
    public static boolean isMcpvpEnabled() { return mcpvpEnabled; }
    public static boolean isMinemenEnabled() { return minemenEnabled; }

    private static final char KIT_SEPARATOR = '\u001f';

    public static Component getProviderTag(Component tags, int index) {
        if (tags == null) return Component.empty();
        String[] values = tags.getString().split("§§", -1);
        if (index >= values.length || values[index].isBlank()) return Component.empty();

        String[] tierAndKit = values[index].split(String.valueOf(KIT_SEPARATOR), 2);
        String tier = tierAndKit[0].trim().toUpperCase(Locale.ROOT);
        String kit = tierAndKit.length > 1 ? tierAndKit[1] : "";
        int color = GameMode.getTierColor(tier.toLowerCase(Locale.ROOT));
        MutableComponent result = Component.empty();
        Mode mode = modeForKit(kit);
        if (mode != null)
            result.append(mode.getIconTag()).append(Component.literal(" "));
        return result.append(Component.literal(tier).setStyle(Style.EMPTY.withColor(color)));
    }

    private static String withKit(String tier, String kit) {
        return tier == null || tier.isBlank() ? "" : tier + KIT_SEPARATOR + (kit == null ? "" : kit);
    }

    private static Mode modeForKit(String kit) {
        if (kit == null || kit.isBlank()) return null;
        String normalized = kit.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return switch (normalized) {
            case "crystal", "crystalpvp" -> Mode.PVPTIERS_CRYSTAL;
            // PVPHQ kit names are normalized by removing spaces and punctuation.
            // Spear has no dedicated glyph in the bundled font, so use the closest
            // existing melee icon rather than silently omitting the icon.
            case "sword", "spear" -> Mode.PVPTIERS_SWORD;
            case "uhc", "shieldlessuhc" -> Mode.PVPTIERS_UHC;
            case "pot", "potion", "netheritepot", "diamondpot", "diamondpotion", "nethpot" -> Mode.PVPTIERS_NETH_POT;
            case "smp", "diamondsmp", "customsmp", "moneysmp" -> Mode.PVPTIERS_SMP;
            case "axe" -> Mode.PVPTIERS_AXE;
            case "mace", "spearmace", "fireballmace" -> Mode.PVPTIERS_MACE;
            case "spearelytra", "elytra" -> Mode.SUBTIERS_ELYTRA;
            case "creeper" -> Mode.SUBTIERS_CREEPER;
            case "manhunt" -> Mode.SUBTIERS_MANHUNT;
            default -> null;
        };
    }
    public static void setPvphqEnabled(boolean value) { pvphqEnabled = value; PLAYER_CACHE.clear(); }
    public static void setMcpvpEnabled(boolean value) { mcpvpEnabled = value; PLAYER_CACHE.clear(); }
    public static void setMinemenEnabled(boolean value) { minemenEnabled = value; PLAYER_CACHE.clear(); }

    private ExtraTierProviders() {
    }

    /**
     * Fetches one compact best-tier tag from each external provider.
     * Failed sources are omitted instead of displaying misleading placeholders.
     */
    public static CompletableFuture<Component> fetch(String playerName) {
        if (playerName == null || playerName.isBlank())
            return CompletableFuture.completedFuture(Component.empty());

        String name = playerName.trim();
        String key = name.toLowerCase(Locale.ROOT);
        CachedTags cached = PLAYER_CACHE.get(key);
        if (cached != null && System.currentTimeMillis() - cached.fetchedAt() < PLAYER_CACHE_TTL_MS)
            return CompletableFuture.completedFuture(cached.tags().copy());

        return PLAYER_REQUESTS.computeIfAbsent(key, ignored ->
                fetchUncached(name).thenApply(tags -> {
                    PLAYER_CACHE.put(key, new CachedTags(tags.copy(), System.currentTimeMillis()));
                    return tags;
                }).whenComplete((tags, error) -> PLAYER_REQUESTS.remove(key))
        );
    }

    private static CompletableFuture<Component> fetchUncached(String name) {
        CompletableFuture<String> pvphq = pvphqEnabled ? lookupPvphq(name).exceptionally(error -> "") : CompletableFuture.completedFuture("");
        CompletableFuture<String> mcpvp = mcpvpEnabled ? lookupMcpvp(name).exceptionally(error -> "") : CompletableFuture.completedFuture("");
        CompletableFuture<String> minemen = minemenEnabled ? lookupMinemen(name).exceptionally(error -> "") : CompletableFuture.completedFuture("");

        return CompletableFuture.allOf(pvphq, mcpvp, minemen).thenApply(ignored -> {
            MutableComponent result = Component.empty();
            result.append(Component.literal(valueOrEmpty(pvphq.join()) + "§§" + valueOrEmpty(mcpvp.join()) + "§§" + valueOrEmpty(minemen.join())));
            return result;
        });
    }
    private static String valueOrEmpty(String value) { return value == null ? "" : value; }

    private static void appendTag(MutableComponent target, String value, int color) {
        if (value == null || value.isBlank())
            return;
        target.append(Component.literal("  | " + value)
                .setStyle(Style.EMPTY.withColor(color)));
    }

    private static CompletableFuture<String> lookupPvphq(String name) {
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
        HttpRequest request = request("https://pvphq.com/api/v1/players/by-name/" + encoded, "application/json");
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() == 404)
                        return "";
                    if (response.statusCode() != 200)
                        throw new IllegalStateException("PVPHQ HTTP " + response.statusCode());

                    JsonElement root = JsonParser.parseString(response.body());
                    if (!root.isJsonObject())
                        return "";
                    JsonObject profile = root.getAsJsonObject();
                    if (!profile.has("ranked") || !profile.get("ranked").isJsonArray())
                        return "";

                    String bestTier = null;
                    String bestKit = null;
                    for (JsonElement element : profile.getAsJsonArray("ranked")) {
                        if (!element.isJsonObject())
                            continue;
                        JsonObject ranked = element.getAsJsonObject();
                        if (ranked.has("unranked") && ranked.get("unranked").getAsBoolean())
                            continue;
                        String tier = primitive(ranked, "tier");
                        if (tier == null || tier.equalsIgnoreCase("unranked"))
                            continue;
                        if (bestTier == null || tierScore(tier) > tierScore(bestTier)) {
                            bestTier = tier;
                            bestKit = primitive(ranked, "gametypeName");
                        }
                    }
                    return bestTier == null ? "" : withKit(bestTier, bestKit);
                });
    }

    private static CompletableFuture<String> lookupMcpvp(String name) {
        return loadMcpvpData().thenApply(data -> {
            if (data == null)
                return "";
            String bestTier = findMcpvpTier(data, name);
            return bestTier == null ? "" : bestTier;
        });
    }

    private static CompletableFuture<JsonElement> loadMcpvpData() {
        long now = System.currentTimeMillis();
        JsonElement cached = mcpvpCache;
        if (cached != null && now - mcpvpCacheAt < MCPVP_CACHE_TTL_MS)
            return CompletableFuture.completedFuture(cached);

        synchronized (ExtraTierProviders.class) {
            cached = mcpvpCache;
            if (cached != null && now - mcpvpCacheAt < MCPVP_CACHE_TTL_MS)
                return CompletableFuture.completedFuture(cached);
            if (mcpvpInFlight != null)
                return mcpvpInFlight;

            HttpRequest request = request("https://www.mcpvp.com/tiers/data", "application/json");
            mcpvpInFlight = HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .thenApply(response -> {
                        if (response.statusCode() != 200)
                            throw new IllegalStateException("MCPvP HTTP " + response.statusCode());
                        JsonElement parsed = JsonParser.parseString(response.body());
                        mcpvpCache = parsed;
                        mcpvpCacheAt = System.currentTimeMillis();
                        return parsed;
                    })
                    .whenComplete((result, error) -> {
                        synchronized (ExtraTierProviders.class) {
                            mcpvpInFlight = null;
                        }
                    });
            return mcpvpInFlight;
        }
    }

    private static String findMcpvpTier(JsonElement element, String playerName) {
        return findMcpvpTier(element, playerName, "");
    }

    private static String findMcpvpTier(JsonElement element, String playerName, String parentKey) {
        if (element == null || element.isJsonNull())
            return null;

        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) {
                String found = findMcpvpTier(child, playerName, parentKey);
                if (found != null)
                    return found;
            }
            return null;
        }

        if (!element.isJsonObject())
            return null;

        JsonObject object = element.getAsJsonObject();
        String name = firstPrimitive(object, "name", "username", "player", "ign");
        if (name != null && name.equalsIgnoreCase(playerName)) {
            String tier = bestTierIn(object);
            if (tier != null)
                return withKit(tier, parentKey);
        }

        for (String key : object.keySet()) {
            JsonElement child = object.get(key);
            if (key.equalsIgnoreCase(playerName)) {
                String tier = bestTierIn(child);
                if (tier != null)
                    return withKit(tier, parentKey);
            }
            String found = findMcpvpTier(child, playerName, key);
            if (found != null)
                return found;
        }
        return null;
    }

    private static String bestTierIn(JsonElement element) {
        List<String> tiers = new ArrayList<>();
        collectTiers(element, tiers);
        return tiers.stream().max((left, right) -> Integer.compare(tierScore(left), tierScore(right))).orElse(null);
    }

    private static void collectTiers(JsonElement element, List<String> tiers) {
        if (element == null || element.isJsonNull())
            return;
        if (element.isJsonPrimitive()) {
            if (element.getAsJsonPrimitive().isString()) {
                String value = element.getAsString().trim().toUpperCase(Locale.ROOT);
                if (value.matches("(?:R)?(?:H|M|L|S)T[1-6]"))
                    tiers.add(value);
            }
            return;
        }
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray())
                collectTiers(child, tiers);
            return;
        }
        for (var entry : element.getAsJsonObject().entrySet())
            collectTiers(entry.getValue(), tiers);
    }

    private static CompletableFuture<String> lookupMinemen(String name) {
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
        HttpRequest request = request("https://minemen.club/player/" + encoded + "/practice/modern",
                "text/html,application/xhtml+xml");
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() == 404)
                        return "";
                    if (response.statusCode() != 200)
                        throw new IllegalStateException("Minemen HTTP " + response.statusCode());

                    String pageText = response.body()
                            .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                            .replaceAll("(?is)<[^>]+>", " ")
                            .replace("&nbsp;", " ")
                            .replace("&amp;", "&")
                            .replace("&#x27;", "'");
                    String bestTier = null;
                    String bestKit = null;
                    for (String kit : MINEMEN_KITS) {
                        Pattern pattern = Pattern.compile("(?i)\\b" + Pattern.quote(kit)
                                + "\\s+((?:H|M|L|S)T[1-6])\\s+Ranked\\b");
                        Matcher matcher = pattern.matcher(pageText);
                        while (matcher.find()) {
                            String tier = matcher.group(1).toUpperCase(Locale.ROOT);
                            if (bestTier == null || tierScore(tier) > tierScore(bestTier)) {
                                bestTier = tier;
                                bestKit = kit;
                            }
                        }
                    }
                    return bestTier == null ? "" : withKit(bestTier, bestKit);
                });
    }

    private static HttpRequest request(String url, String accept) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(7))
                .header("User-Agent", "Tiers-Extra-Providers/1.0 (Fabric client mod)")
                .header("Accept", accept)
                .GET()
                .build();
    }

    private static String primitive(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static String firstPrimitive(JsonObject object, String... keys) {
        for (String key : keys) {
            String value = primitive(object, key);
            if (value != null && !value.isBlank())
                return value;
        }
        return null;
    }

    private static String kitSuffix(String kit) {
        return kit == null || kit.isBlank() ? "" : " " + kit;
    }

    private static int tierScore(String rawTier) {
        if (rawTier == null)
            return 0;
        String tier = rawTier.toUpperCase(Locale.ROOT).replace("R", "");
        Matcher matcher = Pattern.compile("(H|M|L|S)T([1-6])").matcher(tier);
        if (!matcher.matches())
            return 0;
        int tierNumber = Integer.parseInt(matcher.group(2));
        int position = switch (matcher.group(1)) {
            case "H" -> 3;
            case "M" -> 2;
            case "L" -> 1;
            default -> 0;
        };
        return (7 - tierNumber) * 10 + position;
    }
}
