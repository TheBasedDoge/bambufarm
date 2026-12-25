package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.model.Tray;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A job doesn't start on a spool that would run out, once that is switched on. */
class FilamentCheckTest {

    private static final MappingPart PART = new MappingPart(GcodeSource.LIBRARY, "Shelf/Panel.3mf", 1, 1, null, "ASA", null,
            null, null, null);
    private static final String TAG = "A1B2C3D4E5F60718293A4B5C6D7E8F90";

    @TempDir
    Path dir;
    private final Map<Integer, String> trays = new HashMap<>(Map.of(0, "ASA", 2, "ASA", 3, "PLA"));
    private final Map<Integer, Double> read = new HashMap<>();
    private BambuConfig config;
    private SpoolService spools;
    private FilamentCheckService check;
    private AutoQueueService auto;
    private BambuPrinters.PrinterDetail printer;

    @BeforeEach
    void start() {
        config = proxy(BambuConfig.class, name -> dir.resolve("bambu-maintenance.json").toString());
        final BambuPrinter p = proxy(BambuPrinter.class, name -> switch (name) {
            case "getModel" -> BambuConst.PrinterModel.P1S;
            case "getGCodeState" -> BambuConst.GCodeState.FINISH;
            case "isBlocked" -> false;
            case "getAmsTrayTypes" -> trays;
            case "getAmsTrayColors" -> Map.of();
            case "getAmsTrayGrams" -> read;
            default -> throw new UnsupportedOperationException(name);
        });
        printer = new BambuPrinters.PrinterDetail("P1S", "P1S", new AtomicBoolean(true), null, p, null, null);
        spools = new SpoolService();
        spools.config = config;
        spools.mapper = new ObjectMapper();
        final LibraryFileInfo files = new LibraryFileInfo() {
            @Override
            public Optional<String> fileFor(final MappingPart part, final BambuConst.PrinterModel model) {
                return Optional.of(part.path());
            }

            @Override
            public int plateFor(final String path, final int plate) {
                return plate;
            }

            @Override
            public double plateGrams(final String path, final int plate) {
                return 90;
            }
        };
        check = service(files);
        auto = new AutoQueueService();
        auto.fileInfo = files;
        auto.filamentCheck = check;
    }

    private FilamentCheckService service(final LibraryFileInfo files) {
        final FilamentCheckService s = new FilamentCheckService();
        s.config = config;
        s.mapper = new ObjectMapper();
        s.spools = spools;
        s.fileInfo = files;
        s.load();
        return s;
    }

    private Optional<Integer> slot() {
        return auto.resolveForStart(printer, PART).map(AutoQueueService.Candidate::resolvedSlot);
    }

    @Test
    void offUntilSwitchedOn() {
        read.put(0, 5d);
        assertFalse(check.isEnabled());
        assertEquals(Optional.of(0), slot());
    }

    @Test
    void theNextTrayWithEnoughIsUsed() {
        read.put(0, 100d);
        read.put(2, 600d);
        check.set(true, 20);
        assertEquals(Optional.of(2), slot(), "100 g is less than 90 g and 20 g to spare");
        check.set(true, 10);
        assertEquals(Optional.of(0), slot());
    }

    @Test
    void anUnknownAmountIsUsedAsBefore() {
        check.set(true, 20);
        assertEquals(Optional.of(0), slot());
    }

    @Test
    void nothingStartsWhenEverySpoolIsShort() {
        read.put(0, 40d);
        read.put(2, 40d);
        check.set(true, 20);
        assertTrue(slot().isEmpty());
        assertTrue(auto.resolveSlot(printer, PART).isPresent(), "an order that comes in now is still accepted");
        assertEquals(Optional.of("A1 on P1S has about 40 g, Panel needs 90 g"), auto.tooLittleFilament(printer, PART));
    }

    @Test
    void aFixedSlotIsCheckedToo() {
        read.put(2, 40d);
        check.set(true, 20);
        final MappingPart fixed = new MappingPart(GcodeSource.LIBRARY, "Shelf/Panel.3mf", 1, 1, 2, "ASA", null, null, null, null);
        assertTrue(auto.resolveForStart(printer, fixed).isEmpty());
        final MappingPart anyMaterial = new MappingPart(GcodeSource.LIBRARY, "Shelf/Panel.3mf", 1, 1, 2, null, null, null, null, null);
        assertTrue(auto.resolveForStart(printer, anyMaterial).isEmpty());
    }

    @Test
    void theTrackedCountGoesBeforeTheTag() {
        read.put(0, 900d);
        final String id = spools.addSpool("Black", "ASA", "black", 1000, 100);
        spools.updateSpool(id, "Black", "ASA", "black", 1000, 30, 100);
        spools.assign("P1S", 0, id);
        check.set(true, 20);
        assertEquals(Optional.of(2), slot());
    }

    @Test
    void theSettingIsKept() {
        check.set(true, 35);
        final FilamentCheckService again = service(null);
        assertTrue(again.isEnabled());
        assertEquals(35, again.getSpareGrams());
    }

    @Test
    void onlyABambuTagGivesAnAmount() {
        assertEquals(620d, BambuPrinterImpl.gramsLeft(Tray.newBuilder().setTrayUuid(TAG).setRemain(62).setTrayWeight("1000").build()));
        assertNull(BambuPrinterImpl.gramsLeft(Tray.newBuilder().setTrayUuid("0".repeat(32)).setRemain(0).setTrayWeight("0").build()));
        assertNull(BambuPrinterImpl.gramsLeft(Tray.newBuilder().setTrayUuid(TAG).setRemain(-1).setTrayWeight("1000").build()));
        assertNull(BambuPrinterImpl.gramsLeft(Tray.newBuilder().setRemain(50).setTrayWeight("1000").build()));
    }

    @Test
    void eachPlateHasItsOwnGrams() {
        final Map<Integer, Double> grams = LibraryFileInfo.gramsIn("""
                <plate><metadata key="index" value="1"/><metadata key="weight" value="95.70"/>
                <filament id="1" type="ASA" used_m="30" used_g="90.10"/><filament id="2" type="HIPS" used_g="5.60"/></plate>
                <plate><metadata key="index" value="2"/><metadata key="weight" value="12.5"/></plate>
                """);
        assertEquals(Map.of(1, 90.1, 2, 12.5), grams);
    }

    private interface Answer {
        Object to(String method);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<T> type, final Answer answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (p, m, a) -> answer.to(m.getName()));
    }
}
