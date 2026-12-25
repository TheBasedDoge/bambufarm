package com.tfyre.bambu.printer;

import com.tfyre.bambu.BambuConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The profit arithmetic the Profit page and the Overview's "profit today" share, so the two never disagree:
 * income less marketplace fees, a label, and the filament the order's parts take.
 * <p>
 * Filament (and print time) per part is the average of that file's finished prints in history.
 */
@ApplicationScoped
public class ProfitCalculator {

    /** How long a "profit today" figure is reused before it is worked out again - the Overview asks every tick. */
    private static final Duration TODAY_CACHE = Duration.ofSeconds(60);
    /** How far back the eBay fee rate and the average label are taken from. */
    private static final Duration RECENT = Duration.ofDays(90);

    @Inject
    SalesService salesService;
    @Inject
    PrintHistoryService history;
    @Inject
    EtsyMappingService etsyMappings;
    @Inject
    EbayMappingService ebayMappings;
    @Inject
    BambuConfig config;

    /** Average of the finished prints of one file. */
    public record FileCost(double grams, double seconds) {
    }

    /**
     * Today's orders, priced.
     *
     * @param orders     orders received today (local day), cancelled ones left out
     * @param estimated  true when any fee or label in it is an estimate rather than what the marketplace charged
     * @param incomplete true when a part has no finished print on record, or a line isn't mapped, so its
     *                   filament is missing and the profit is overstated
     */
    public record Today(double profit, double income, int orders, boolean estimated, boolean incomplete) {
    }

    private volatile Today cachedToday;
    private volatile Instant cachedAt = Instant.MIN;
    private volatile LocalDate cachedDay;

    /** Average filament and duration per file (lower-case base name), from the prints that finished. */
    public Map<String, FileCost> fileCosts() {
        final Map<String, double[]> sums = new HashMap<>(); // grams, prints with grams, seconds, prints
        for (final PrintHistoryService.PrintJob j : history.getJobs()) {
            if (!"Finished".equals(j.result()) || j.file() == null || j.file().isBlank()) {
                continue;
            }
            final double[] s = sums.computeIfAbsent(baseName(j.file()), k -> new double[4]);
            if (j.grams() > 0) {
                s[0] += j.grams();
                s[1]++;
            }
            s[2] += j.durationSeconds();
            s[3]++;
        }
        final Map<String, FileCost> out = new HashMap<>();
        sums.forEach((file, s) -> out.put(file, new FileCost(s[1] > 0 ? s[0] / s[1] : 0, s[3] > 0 ? s[2] / s[3] : 0)));
        return out;
    }

    /** The parts a sale line's mapping prints; empty when the line isn't mapped. */
    public List<MappingPart> partsOf(final SalesService.Sale sale) {
        if (sale.mappingKey() == null || sale.mappingKey().isBlank()) {
            return List.of();
        }
        if ("etsy".equals(sale.market())) {
            final EtsyMappingService.MappingEntry e = etsyMappings.entry(sale.mappingKey()).orElse(null);
            return e == null || e.parts() == null ? List.of() : e.parts();
        }
        final EbayMappingService.MappingEntry e = ebayMappings.entry(sale.mappingKey()).orElse(null);
        return e == null || e.parts() == null ? List.of() : e.parts();
    }

    /** Etsy's fees for a line by the configured formula (Etsy's API doesn't report them). */
    public static double etsyFee(final SalesService.Sale sale, final SalesService.Settings settings) {
        return settings.etsyFeePercent() / 100.0 * (sale.revenue() + sale.shippingShare())
                + settings.etsyFeePerOrder() * sale.orderShare();
    }

    /**
     * eBay's fee as a share of what buyers paid, from recent lines where eBay has reported it. eBay assesses its fee
     * some time after the sale, so a fresh order carries none yet; this is what stands in for it.
     */
    public static double ebayFeeRate(final List<SalesService.Sale> sales, final Instant from) {
        double fees = 0;
        double paid = 0;
        for (final SalesService.Sale s : sales) {
            final Instant at = parse(s.date());
            if (!"ebay".equals(s.market()) || s.cancelled() || s.marketFee() <= 0 || at == null || at.isBefore(from)) {
                continue;
            }
            fees += s.marketFee();
            paid += s.revenue() + s.shippingShare();
        }
        return paid > 0 ? fees / paid : 0;
    }

    /** Profit on the orders received today, local time. Reused for a minute. */
    public Today today() {
        final Instant now = Instant.now();
        final LocalDate day = LocalDate.now(ZoneId.systemDefault());
        final Today c = cachedToday;
        if (c != null && day.equals(cachedDay) && Duration.between(cachedAt, now).compareTo(TODAY_CACHE) < 0) {
            return c;
        }
        final Today fresh = priceDay(day, now);
        cachedToday = fresh;
        cachedDay = day;
        cachedAt = now;
        return fresh;
    }

    private Today priceDay(final LocalDate day, final Instant now) {
        final List<SalesService.Sale> sales = salesService.getSales();
        final SalesService.Settings settings = salesService.getSettings();
        final SalesService.LabelCosts labels = salesService.labelCosts(now.minus(RECENT));
        final double ebayRate = ebayFeeRate(sales, now.minus(RECENT));
        final Map<String, FileCost> costs = fileCosts();
        final double perGram = config.costPerKg() / 1000.0;
        final ZoneId zone = ZoneId.systemDefault();

        double income = 0;
        double out = 0;
        boolean estimated = false;
        boolean incomplete = false;
        final Set<String> orders = new HashSet<>();
        for (final SalesService.Sale sale : sales) {
            final Instant at = parse(sale.date());
            if (at == null || sale.cancelled() || !day.equals(at.atZone(zone).toLocalDate())) {
                continue;
            }
            orders.add(sale.market() + "|" + sale.orderId());
            final double paid = sale.revenue() + sale.shippingShare();
            income += paid;
            if ("etsy".equals(sale.market())) {
                out += etsyFee(sale, settings);
                estimated = true; // a formula, always
            } else if (sale.marketFee() > 0) {
                out += sale.marketFee();
            } else {
                out += ebayRate * paid;
                estimated = true;
            }
            out += labels.forSale(sale);
            // A label for today's order is rarely on record yet - the average stands in for it.
            if (!("ebay".equals(sale.market()) && labels.ebayByOrder().containsKey(sale.orderId()))) {
                estimated = true;
            }
            final List<MappingPart> parts = partsOf(sale);
            if (parts.isEmpty()) {
                incomplete = true;
            }
            for (final MappingPart part : parts) {
                final FileCost cost = costs.get(baseName(part.path()));
                if (cost == null) {
                    incomplete = true;
                    continue;
                }
                out += Math.max(1, sale.quantity()) * part.copiesPerUnit() * cost.grams() * perGram;
            }
        }
        return new Today(income - out, income, orders.size(), estimated, incomplete);
    }

    public static String baseName(final String path) {
        if (path == null) {
            return "";
        }
        final String p = path.replace('\\', '/');
        return p.substring(p.lastIndexOf('/') + 1).toLowerCase(Locale.ENGLISH);
    }

    private static Instant parse(final String date) {
        try {
            return date == null ? null : Instant.parse(date);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
