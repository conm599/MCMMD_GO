/* 文件职责：验证 SettingsSchema 的页签/键唯一性、默认值合法性、简易/严谨双文案对称性与搜索/强转边界。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.ItemType;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsSchemaTest {

    @Test
    void tabIdsAndItemKeysAreUniqueAndBackReferenced() {
        List<SettingTab> tabs = SettingsSchema.buildTabs();
        assertFalse(tabs.isEmpty());

        Set<String> tabIds = new HashSet<>();
        Set<String> itemKeys = new HashSet<>();
        for (SettingTab tab : tabs) {
            assertTrue(tabIds.add(tab.id()), "Duplicate tab id: " + tab.id());
            assertFalse(tab.displayName(true).isBlank(), "Blank simple tab name: " + tab.id());
            assertFalse(tab.displayName(false).isBlank(), "Blank rigorous tab name: " + tab.id());
            for (SettingItem item : tab.allItems()) {
                assertTrue(itemKeys.add(item.key), "Duplicate item key: " + item.key);
                assertEquals(tab, item.tab, "Missing tab back-ref on: " + item.key);
            }
        }
    }

    @Test
    void everyItemHasSymmetricSimpleAndRigorousCopyAndValidDefaults() {
        List<SettingTab> tabs = SettingsSchema.buildTabs();
        ConfigData defaults = new ConfigData();

        for (SettingItem item : SettingsSchema.allItems(tabs)) {
            assertFalse(item.displayLabel(true).isBlank(), "Blank simple label: " + item.key);
            assertFalse(item.displayLabel(false).isBlank(), "Blank rigorous label: " + item.key);

            boolean simpleHasHint = !item.displayHint(true).isEmpty();
            boolean rigorousHasHint = !item.displayHint(false).isEmpty();
            assertEquals(simpleHasHint, rigorousHasHint, "Hint symmetry mismatch: " + item.key);

            boolean simpleHasWarn = !item.displayWarning(true).isEmpty();
            boolean rigorousHasWarn = !item.displayWarning(false).isEmpty();
            assertEquals(simpleHasWarn, rigorousHasWarn, "Warning symmetry mismatch: " + item.key);

            boolean simpleHasDep = !item.displayDependsHint(true).isEmpty();
            boolean rigorousHasDep = !item.displayDependsHint(false).isEmpty();
            assertEquals(simpleHasDep, rigorousHasDep, "DependsHint symmetry mismatch: " + item.key);

            assertFalse(item.isModified(defaults),
                    "Fresh ConfigData should match schema default for: " + item.key
                            + " (current=" + item.get(defaults) + ", default=" + item.defaultValue + ")");

            if (item.type == ItemType.NUMBER) {
                double def = ((Number) item.defaultValue).doubleValue();
                assertTrue(item.min <= item.max, "min > max for: " + item.key);
                assertTrue(def >= item.min && def <= item.max, "default out of range for: " + item.key);
                assertTrue(item.step > 0.0, "step must be positive for: " + item.key);
            } else if (item.type == ItemType.ENUM) {
                assertFalse(item.options.isEmpty(), "Empty enum options: " + item.key);
                boolean containsDefault = false;
                for (EnumOption option : item.options) {
                    assertFalse(option.displayLabel(item.key, true).isBlank(), "Blank simple option: " + item.key);
                    assertFalse(option.displayLabel(item.key, false).isBlank(), "Blank rigorous option: " + item.key);
                    if (option.value().equals(String.valueOf(item.defaultValue))) {
                        containsDefault = true;
                    }
                }
                assertTrue(containsDefault, "Enum default not in options: " + item.key);
            }

            item.set(defaults, item.defaultValue);
            assertFalse(item.isModified(defaults), "Round-trip default failed for: " + item.key);
        }
    }

    @Test
    void basicItemsIsSubsetAndIrisSamplingLodSetterCoercesSafely() {
        List<SettingTab> tabs = SettingsSchema.buildTabs();
        List<SettingItem> all = SettingsSchema.allItems(tabs);
        List<SettingItem> basic = SettingsSchema.basicItems(tabs);

        assertFalse(basic.isEmpty());
        assertTrue(basic.size() < all.size());
        assertTrue(all.containsAll(basic));
        assertTrue(basic.stream().allMatch(item -> item.basic));
        assertFalse(all.stream().anyMatch(item -> "debugRapidDeathCount".equals(item.key)));

        SettingItem irisLod = all.stream()
                .filter(item -> "irisSamplingLod".equals(item.key))
                .findFirst()
                .orElseThrow();
        ConfigData data = new ConfigData();
        irisLod.set(data, "not_a_number");
        assertEquals(2, data.irisSamplingLod);
        irisLod.set(data, "-5");
        assertEquals(0, data.irisSamplingLod);
        irisLod.set(data, "99");
        assertEquals(3, data.irisSamplingLod);

        assertTrue(irisLod.matchesSearch("光影", true));
        assertTrue(irisLod.matchesSearch("irissamplinglod", false));
        assertTrue(irisLod.matchesSearch("", true));
        assertNotNull(irisLod.formatValue("2", false));

        SettingItem motionVec = all.stream()
                .filter(item -> "irisMotionVectorEnabled".equals(item.key))
                .findFirst()
                .orElseThrow();
        assertTrue(motionVec.experimental);
        assertFalse(motionVec.basic);
        assertEquals(Boolean.TRUE, motionVec.defaultValue);
        assertTrue(data.irisMotionVectorEnabled);
        motionVec.set(data, Boolean.FALSE);
        assertFalse(data.irisMotionVectorEnabled);
        assertTrue(motionVec.matchesSearch("运动向量", true));
        assertTrue(motionVec.matchesSearch("motion_vectors", false));
    }
}
