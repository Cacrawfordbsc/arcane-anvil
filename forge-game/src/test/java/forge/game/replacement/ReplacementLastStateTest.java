package forge.game.replacement;

import forge.game.ability.AbilityKey;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.util.Lang;
import forge.util.Localizer;
import org.testng.AssertJUnit;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public class ReplacementLastStateTest {
    @BeforeClass
    public void initializeLanguageResources() {
        Path languages = Path.of("..", "forge-gui", "res", "languages");
        if (!Files.isRegularFile(languages.resolve("en-US.properties"))) {
            languages = Path.of("forge-gui", "res", "languages");
        }
        AssertJUnit.assertTrue("Missing Forge language resources: " + languages.toAbsolutePath(),
                Files.isRegularFile(languages.resolve("en-US.properties")));
        Localizer.getInstance().initialize("en-US", languages.toAbsolutePath().normalize().toString());
        Lang.createInstance("en-US");
    }

    private static AbilitySub amountAbility() {
        return new AbilitySub(ApiType.ReplaceEffect, null, null,
                Map.of("VarName", "LifeGained", "VarValue", "2"));
    }

    @Test
    public void repeatedNumericReplacementDoesNotKeepSnapshots() {
        SpellAbility sa = amountAbility();
        for (int i = 0; i < 150; i++) {
            try (SpellAbility.LastStateScope scope = ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa)) {
                AssertJUnit.assertNotNull(scope);
                sa.setLastStateBattlefield(CardCollection.EMPTY);
                sa.setLastStateGraveyard(CardCollection.EMPTY);
                AssertJUnit.assertNotNull(sa.getLastStateBattlefield());
                AssertJUnit.assertNotNull(sa.getLastStateGraveyard());
            }
            AssertJUnit.assertNull(sa.getLastStateBattlefield());
            AssertJUnit.assertNull(sa.getLastStateGraveyard());
        }
    }

    @Test
    public void numericUpdateStillWorksAndLaterLkiCopiesHaveNoOldSnapshots() {
        Card host = new Card(1, null);
        AbilitySub sa = new AbilitySub(ApiType.ReplaceEffect, host, null,
                Map.of("VarName", "LifeGained", "VarValue", "2"));
        Map<AbilityKey, Object> event = AbilityKey.newMap();
        event.put(AbilityKey.LifeGained, 1);
        try (SpellAbility.LastStateScope scope = ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa)) {
            AssertJUnit.assertNotNull(scope);
            sa.setLastStateBattlefield(new CardCollection(host));
            sa.setLastStateGraveyard(CardCollection.EMPTY);
            sa.setReplacingObject(AbilityKey.OriginalParams, event);
            sa.resolve();
            AssertJUnit.assertEquals(2, event.get(AbilityKey.LifeGained));
            AssertJUnit.assertEquals(ReplacementResult.Updated, event.get(AbilityKey.ReplacementResult));
            AssertJUnit.assertSame(host, sa.getLastStateBattlefield().getFirst());
        }
        SpellAbility copy = sa.copy(host, true);
        AssertJUnit.assertNotNull(copy);
        AssertJUnit.assertNull(copy.getLastStateBattlefield());
        AssertJUnit.assertNull(copy.getLastStateGraveyard());
        AssertJUnit.assertEquals(2, event.get(AbilityKey.LifeGained));
    }

    @Test
    public void nestedScopeRestoresExactOuterSnapshots() {
        SpellAbility sa = amountAbility();
        try (SpellAbility.LastStateScope outer = ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa)) {
            AssertJUnit.assertNotNull(outer);
            sa.setLastStateBattlefield(CardCollection.EMPTY);
            sa.setLastStateGraveyard(CardCollection.EMPTY);
            CardCollection outerBattlefield = sa.getLastStateBattlefield();
            CardCollection outerGraveyard = sa.getLastStateGraveyard();
            try (SpellAbility.LastStateScope inner = ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa)) {
                AssertJUnit.assertNotNull(inner);
                sa.setLastStateBattlefield(CardCollection.EMPTY);
                sa.setLastStateGraveyard(CardCollection.EMPTY);
                AssertJUnit.assertNotSame(outerBattlefield, sa.getLastStateBattlefield());
                AssertJUnit.assertNotSame(outerGraveyard, sa.getLastStateGraveyard());
            }
            AssertJUnit.assertSame(outerBattlefield, sa.getLastStateBattlefield());
            AssertJUnit.assertSame(outerGraveyard, sa.getLastStateGraveyard());
        }
        AssertJUnit.assertNull(sa.getLastStateBattlefield());
        AssertJUnit.assertNull(sa.getLastStateGraveyard());
    }

    @Test
    public void scopeRestoresSnapshotsAfterException() {
        SpellAbility sa = amountAbility();
        RuntimeException failure = new RuntimeException("simulated resolution failure");
        try (SpellAbility.LastStateScope scope = ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa)) {
            AssertJUnit.assertNotNull(scope);
            sa.setLastStateBattlefield(CardCollection.EMPTY);
            sa.setLastStateGraveyard(CardCollection.EMPTY);
            throw failure;
        } catch (RuntimeException e) {
            AssertJUnit.assertSame(failure, e);
        }
        AssertJUnit.assertNull(sa.getLastStateBattlefield());
        AssertJUnit.assertNull(sa.getLastStateGraveyard());
    }

    @Test
    public void complexAndBufferedReplacementsAreNotScoped() {
        AbilitySub sa = amountAbility();
        AssertJUnit.assertNull(ReplacementHandler.scopedLastState(ReplacementType.DamageDone, sa));
        AssertJUnit.assertNull(ReplacementHandler.scopedLastState(ReplacementType.GainLife, null));
        AssertJUnit.assertNull(ReplacementHandler.scopedLastState(ReplacementType.GainLife,
                new AbilitySub(ApiType.ReplaceEffect, null, null, Map.of("VarType", "Card"))));
        sa.setSubAbility(amountAbility());
        AssertJUnit.assertNull(ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa));
        AssertJUnit.assertNull(ReplacementHandler.scopedLastState(ReplacementType.GainLife, sa.getSubAbility()));
    }
}
