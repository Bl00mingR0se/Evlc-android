package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class KodiSettingsSchemaTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun wrap(inner: String, version: String = "1") =
        "<?xml version=\"1.0\" ?>\n<settings version=\"$version\"><section id=\"plugin.video.test\">" +
            "<category id=\"c\" label=\"30001\"><group id=\"g\" label=\"30002\">$inner</group></category></section></settings>"

    private fun schemaOf(xml: String): KodiSettingsSchema {
        val result = KodiSettingsParser.parse(xml.toByteArray(Charsets.UTF_8))
        assertTrue("should be read, was $result", result is KodiSettingsResult.Ok)
        return (result as KodiSettingsResult.Ok).schema
    }

    private fun settings(inner: String) = schemaOf(wrap(inner))

    private fun one(inner: String): KodiSetting = settings(inner).settings.values.first()

    /** Invented, in the shape of the settings of a real add-on */
    private val sample = """
        <?xml version="1.0" ?>
        <settings version="1">
            <section id="plugin.video.test">
                <!-- General -->
                <category id="general" label="30001" help="">
                    <group id="1" label="30010">
                        <setting id="titlelanguage" type="integer" label="30011" help="">
                            <level>0</level>
                            <default>1</default>
                            <constraints>
                                <options>
                                    <option label="Romaji (Shingeki no Kyojin)">0</option>
                                    <option label="30012">1</option>
                                </options>
                            </constraints>
                            <control type="spinner" format="string"/>
                        </setting>
                        <setting id="history" type="boolean" label="30013" help="30014">
                            <level>0</level>
                            <default>true</default>
                            <control type="toggle"/>
                        </setting>
                        <setting id="perpage" type="integer" label="30015" help="">
                            <level>1</level>
                            <default>20</default>
                            <constraints>
                                <minimum>1</minimum>
                                <step>1</step>
                                <maximum>50</maximum>
                            </constraints>
                            <control type="slider" format="integer">
                                <popup>false</popup>
                            </control>
                            <dependencies>
                                <dependency type="visible" setting="history">true</dependency>
                            </dependencies>
                        </setting>
                    </group>
                </category>
                <category id="providers" label="30002" help="">
                    <group id="2" label="30020">
                        <setting id="torrent.enabled" type="boolean" label="30021" help="">
                            <level>0</level>
                            <default>false</default>
                            <control type="toggle"/>
                        </setting>
                        <setting id="torrent.config" type="list[string]" label="30022" help="" parent="torrent.enabled">
                            <level>0</level>
                            <default>a,b</default>
                            <constraints>
                                <delimiter>,</delimiter>
                                <options sort="ascending">
                                    <option>a</option>
                                    <option>b</option>
                                    <option>c</option>
                                </options>
                            </constraints>
                            <control type="list" format="string">
                                <multiselect>true</multiselect>
                                <hidevalue>true</hidevalue>
                            </control>
                        </setting>
                        <setting id="state.timestamp" type="number" label="" help="">
                            <level>4</level>
                            <default>0</default>
                        </setting>
                        <setting id="wizard" type="action" label="30030" help="">
                            <level>0</level>
                            <data>RunPlugin(plugin://plugin.video.test/wizard)</data>
                            <control type="button" format="action">
                                <close>true</close>
                            </control>
                        </setting>
                    </group>
                </category>
            </section>
        </settings>
    """.trimIndent()

    // ---- the shapes of a real file -------------------------------------------------------------------------------------------

    @Test
    fun categoriesGroupsAndSettingsAreReadInOrder() {
        val schema = schemaOf(sample)
        assertEquals(listOf("general", "providers"), schema.categories.map { it.id })
        assertEquals(listOf("1"), schema.categories[0].groups.map { it.id })
        assertEquals(listOf("titlelanguage", "history", "perpage"), schema.categories[0].groups[0].settings.map { it.id })
        assertEquals(listOf("torrent.enabled", "torrent.config", "state.timestamp", "wizard"), schema.categories[1].groups[0].settings.map { it.id })
        assertEquals(7, schema.settings.size)
        assertEquals(0, schema.skipped)
        assertSame(schema.settings["history"], schema["history"])
        assertNull(schema["nothing"])
        assertEquals(30001, schema.categories[0].label?.stringId)
        assertNull(schema.categories[0].help)
    }

    @Test
    fun aChoiceHasItsOptionsAndLabels() {
        val setting = KodiSettingsParser.parse(sample.toByteArray()).let { (it as KodiSettingsResult.Ok).schema["titlelanguage"]!! }
        assertEquals(KodiSettingType.INTEGER, setting.type)
        assertEquals(KodiControlType.SPINNER, setting.control?.type)
        assertEquals("string", setting.control?.format)
        assertEquals("1", setting.default)
        assertEquals(listOf("0", "1"), setting.constraints.options.map { it.value })
        assertEquals("Romaji (Shingeki no Kyojin)", setting.constraints.options[0].label?.raw)
        assertNull(setting.constraints.options[0].label?.stringId)
        assertEquals(30012, setting.constraints.options[1].label?.stringId)
        assertEquals(30011, setting.label?.stringId)
    }

    @Test
    fun aSliderHasItsRange() {
        val setting = (KodiSettingsParser.parse(sample.toByteArray()) as KodiSettingsResult.Ok).schema["perpage"]!!
        assertEquals(KodiControlType.SLIDER, setting.control?.type)
        assertEquals(1.0, setting.constraints.minimum!!, 0.0)
        assertEquals(1.0, setting.constraints.step!!, 0.0)
        assertEquals(50.0, setting.constraints.maximum!!, 0.0)
        assertFalse(setting.control!!.popup)
        assertEquals(1, setting.level)
        assertEquals(1, setting.rules.size)
        assertEquals(KodiRuleType.VISIBLE, setting.rules[0].type)
    }

    @Test
    fun aListHasItsDelimiterAndItsFlags() {
        val setting = (KodiSettingsParser.parse(sample.toByteArray()) as KodiSettingsResult.Ok).schema["torrent.config"]!!
        assertEquals(KodiSettingType.LIST, setting.type)
        assertEquals("list[string]", setting.typeName)
        assertEquals(",", setting.constraints.delimiter)
        assertEquals(KodiSort.ASCENDING, setting.constraints.sort)
        assertEquals(listOf("a", "b", "c"), setting.constraints.options.map { it.value })
        assertNull(setting.constraints.options[0].label)
        assertTrue(setting.control!!.multiSelect)
        assertTrue(setting.control!!.hideValue)
        assertEquals("torrent.enabled", setting.parent)
        assertEquals("a,b", setting.default)
    }

    @Test
    fun aSettingWithoutAControlAndAnActionAreRead() {
        val schema = schemaOf(sample)
        val hidden = schema["state.timestamp"]!!
        assertNull(hidden.control)
        assertEquals(4, hidden.level)
        assertEquals(KodiSettingType.NUMBER, hidden.type)
        assertNull(hidden.label)
        val action = schema["wizard"]!!
        assertEquals(KodiSettingType.ACTION, action.type)
        assertEquals("RunPlugin(plugin://plugin.video.test/wizard)", action.action)
        assertEquals(KodiControlType.BUTTON, action.control?.type)
        assertTrue(action.control!!.close)
    }

    @Test
    fun everyKindOfListIsAList() {
        for (type in listOf("list[string]", "list[integer]", "list[addon]", "List[Integer]")) {
            assertEquals(type, KodiSettingType.LIST, one("<setting id=\"a\" type=\"$type\"/>").type)
        }
        assertEquals(KodiSettingType.OTHER, one("<setting id=\"a\" type=\"list\"/>").type)
    }

    @Test
    fun groupsKeepTheirIdsAndLabels() {
        val group = schemaOf(sample).categories[0].groups[0]
        assertEquals("1", group.id)
        assertEquals(30010, group.label?.stringId)
    }

    @Test
    fun aControlHasItsFlags() {
        val masked = one("<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"><hidden>true</hidden><heading>30001</heading></control></setting>").control!!
        assertTrue(masked.masked)
        assertFalse(masked.hideValue)
        assertEquals(30001, masked.heading?.stringId)
        val hideValue = one("<setting id=\"a\" type=\"string\"><control type=\"list\" format=\"string\"><hidevalue>true</hidevalue></control></setting>").control!!
        assertTrue(hideValue.hideValue)
        assertFalse(hideValue.masked)
        val plain = one("<setting id=\"a\" type=\"string\"><control type=\"Edit\" format=\"STRING\"/></setting>").control!!
        assertEquals(KodiControlType.EDIT, plain.type)
        assertEquals("edit", plain.typeName)
        assertEquals("string", plain.format)
        assertFalse(plain.masked)
        assertFalse(plain.hideValue)
        assertFalse(plain.multiSelect)
        assertFalse(plain.popup)
        assertFalse(plain.close)
        assertNull(plain.heading)
        assertEquals(KodiControlType.OTHER, one("<setting id=\"a\" type=\"string\"><control type=\"colorbutton\"/></setting>").control!!.type)
    }

    @Test
    fun theDataOfAnActionIsTrimmedAndAnEmptyOneIsNone() {
        assertEquals("RunPlugin(x)", one("<setting id=\"a\" type=\"action\"><data>\n   RunPlugin(x)\n  </data></setting>").action)
        assertNull(one("<setting id=\"a\" type=\"action\"><data>   </data></setting>").action)
        assertNull(one("<setting id=\"a\" type=\"action\"/>").action)
    }

    @Test
    fun constraintsGivenInPartKeepTheDefaultsOfTheRest() {
        val c = one("<setting id=\"a\" type=\"string\"><constraints><allowempty>true</allowempty></constraints></setting>").constraints
        assertTrue(c.allowEmpty)
        assertTrue(c.writable)
        assertEquals("|", c.delimiter)
        assertEquals(KodiSort.NONE, c.sort)
        assertFalse(c.dynamicOptions)
        assertTrue(c.options.isEmpty())
        assertNull(c.minimum)
        assertNull(c.maximum)
        assertNull(c.step)
        val long = one("<setting id=\"a\" type=\"list[string]\"><constraints><delimiter>;;;;;;</delimiter></constraints></setting>").constraints
        assertEquals(";;;;", long.delimiter)
    }

    @Test
    fun theTypeNameIsReadInAnyCase() {
        assertEquals(KodiSettingType.LIST, one("<setting id=\"a\" type=\"list[String]\"><default/></setting>").type)
        assertEquals(KodiSettingType.BOOLEAN, one("<setting id=\"a\" type=\"Boolean\"/>").type)
        assertEquals(KodiSettingType.BOOLEAN, one("<setting id=\"a\" type=\"bool\"/>").type)
        assertEquals(KodiSettingType.OTHER, one("<setting id=\"a\" type=\"addon\"/>").type)
        assertEquals("addon", one("<setting id=\"a\" type=\"addon\"/>").typeName)
    }

    // ---- defaults ------------------------------------------------------------------------------------------------------------

    @Test
    fun theDefaultOfASettingThatHasNoneIsTheEmptyValueOfItsType() {
        assertEquals("false", one("<setting id=\"a\" type=\"boolean\"/>").defaultValue)
        assertEquals("0", one("<setting id=\"a\" type=\"integer\"/>").defaultValue)
        assertEquals("0", one("<setting id=\"a\" type=\"number\"/>").defaultValue)
        assertEquals("", one("<setting id=\"a\" type=\"string\"/>").defaultValue)
        assertNull(one("<setting id=\"a\" type=\"string\"/>").default)
    }

    @Test
    fun anEmptyDefaultMeansEmptyForATextAndNoneForANumber() {
        assertEquals("", one("<setting id=\"a\" type=\"string\"><default /></setting>").default)
        assertEquals("", one("<setting id=\"a\" type=\"list[string]\"><default/></setting>").default)
        assertNull(one("<setting id=\"a\" type=\"integer\"><default/></setting>").default)
        assertEquals("0", one("<setting id=\"a\" type=\"integer\"><default/></setting>").defaultValue)
        assertEquals("false", one("<setting id=\"a\" type=\"boolean\"><default></default></setting>").defaultValue)
    }

    @Test
    fun theDefaultOfATextIsKeptAsItIsAndANumberIsTrimmed() {
        assertEquals(" two words ", one("<setting id=\"a\" type=\"string\"><default> two words </default></setting>").default)
        assertEquals("5", one("<setting id=\"a\" type=\"integer\"><default>\n  5\n</default></setting>").default)
    }

    // ---- rules ---------------------------------------------------------------------------------------------------------------

    private fun rule(inner: String): KodiExpr {
        val setting = one("<setting id=\"a\" type=\"boolean\"><dependencies>$inner</dependencies></setting>")
        assertEquals(1, setting.rules.size)
        return setting.rules[0].expr
    }

    private fun KodiExpr.asTest(): KodiExpr.Test {
        assertTrue("should be a single test, was $this", this is KodiExpr.Test)
        return this as KodiExpr.Test
    }

    @Test
    fun theShortFormOfARule() {
        val t = rule("<dependency type=\"visible\" setting=\"x\">true</dependency>").asTest()
        assertEquals("x", t.setting)
        assertEquals(KodiOperator.IS, t.operator)
        assertFalse(t.negated)
        assertEquals("true", t.value)
    }

    @Test
    fun theShortFormMayNameAnOperator() {
        val t = rule("<dependency type=\"visible\" setting=\"x\" operator=\"!is\">3</dependency>").asTest()
        assertEquals(KodiOperator.IS, t.operator)
        assertTrue(t.negated)
        assertEquals("3", t.value)
    }

    @Test
    fun theLongFormOfARule() {
        val t = rule("<dependency type=\"visible\"><condition operator=\"is\" setting=\"x\">  yes </condition></dependency>").asTest()
        assertEquals("x", t.setting)
        assertEquals("yes", t.value)
        val noOperator = rule("<dependency type=\"visible\"><condition setting=\"x\">1</condition></dependency>").asTest()
        assertEquals(KodiOperator.IS, noOperator.operator)
    }

    @Test
    fun allTheOperators() {
        fun op(name: String) = rule("<dependency type=\"visible\" setting=\"x\" operator=\"$name\">1</dependency>").asTest()
        assertEquals(KodiOperator.LESS_THAN, op("lessthan").operator)
        assertEquals(KodiOperator.GREATER_THAN, op("GreaterThan").operator)
        assertEquals(KodiOperator.CONTAINS, op("contains").operator)
        assertTrue(op("!contains").negated)
        assertEquals(KodiOperator.CONTAINS, op("!contains").operator)
    }

    @Test
    fun andAndOrCombineConditions() {
        val and = rule(
            "<dependency type=\"visible\"><and><condition setting=\"x\">1</condition><condition setting=\"y\" operator=\"!is\">2</condition></and></dependency>"
        )
        assertTrue(and is KodiExpr.All)
        assertEquals(2, (and as KodiExpr.All).items.size)
        val or = rule(
            "<dependency type=\"enable\"><or><condition setting=\"x\">1</condition><and><condition setting=\"y\">1</condition><condition setting=\"z\">1</condition></and></or></dependency>"
        )
        assertTrue(or is KodiExpr.Any)
        assertTrue((or as KodiExpr.Any).items[1] is KodiExpr.All)
    }

    @Test
    fun severalConditionsDirectlyUnderADependencyAreAllNeeded() {
        val both = rule("<dependency type=\"visible\"><condition setting=\"x\">1</condition><condition setting=\"y\">1</condition></dependency>")
        assertTrue(both is KodiExpr.All)
        assertEquals(2, (both as KodiExpr.All).items.size)
    }

    @Test
    fun severalRulesOfASettingAreAllKept() {
        val setting = one(
            "<setting id=\"a\" type=\"boolean\"><dependencies>" +
                "<dependency type=\"visible\" setting=\"x\">true</dependency>" +
                "<dependency type=\"visible\" setting=\"y\">3</dependency>" +
                "<dependency type=\"enable\" setting=\"z\">1</dependency>" +
                "</dependencies></setting>"
        )
        assertEquals(listOf(KodiRuleType.VISIBLE, KodiRuleType.VISIBLE, KodiRuleType.ENABLE), setting.rules.map { it.type })
    }

    @Test
    fun aConditionThatCannotBeJudgedIsUnknown() {
        assertSame(KodiExpr.Unknown, rule("<dependency type=\"visible\" setting=\"x\" operator=\"sortof\">1</dependency>"))
        assertSame(KodiExpr.Unknown, rule("<dependency type=\"visible\"><condition on=\"property\" name=\"InfoBool\">Player.HasMedia</condition></dependency>"))
        assertSame(KodiExpr.Unknown, rule("<dependency type=\"visible\"><condition>true</condition></dependency>"))
        assertSame(KodiExpr.Unknown, rule("<dependency type=\"visible\"></dependency>"))
        assertSame(KodiExpr.Unknown, rule("<dependency type=\"visible\"><nonsense/></dependency>"))
    }

    @Test
    fun aConditionAboutAPropertyOfKodiIsNeverATestOfASetting() {
        val expr = rule("<dependency type=\"visible\"><condition on=\"property\" name=\"InfoBool\" setting=\"enabled\">true</condition></dependency>")
        assertSame(KodiExpr.Unknown, expr)
    }

    @Test
    fun aLongListOfConditionsIsCutShort() {
        val conditions = (1..100).joinToString("") { "<condition setting=\"x$it\">1</condition>" }
        val and = rule("<and>$conditions</and>".let { "<dependency type=\"visible\">$it</dependency>" })
        assertEquals(KodiSettingsParser.MAX_EXPR_ITEMS, (and as KodiExpr.All).items.size)
        val or = rule("<dependency type=\"visible\"><or>$conditions</or></dependency>")
        assertEquals(KodiSettingsParser.MAX_EXPR_ITEMS, (or as KodiExpr.Any).items.size)
        val flat = rule("<dependency type=\"visible\">$conditions</dependency>")
        assertEquals(KodiSettingsParser.MAX_EXPR_ITEMS, (flat as KodiExpr.All).items.size)
    }

    @Test
    fun aRuleOfAnotherTypeIsLeftOut() {
        val setting = one(
            "<setting id=\"a\" type=\"boolean\"><dependencies>" +
                "<dependency type=\"update\" setting=\"x\">true</dependency>" +
                "<dependency setting=\"x\">true</dependency>" +
                "<dependency type=\"visible\" setting=\"y\">true</dependency>" +
                "</dependencies></setting>"
        )
        assertEquals(1, setting.rules.size)
        assertEquals(KodiRuleType.VISIBLE, setting.rules[0].type)
    }

    @Test
    fun nestingOfConditionsIsLimited() {
        var inner = "<condition setting=\"x\">1</condition>"
        repeat(40) { inner = "<and>$inner</and>" }
        val expr = rule("<dependency type=\"visible\">$inner</dependency>")
        var depth = 0
        var node: KodiExpr = expr
        while (node is KodiExpr.All) {
            depth++
            node = node.items.first()
        }
        assertTrue("depth $depth", depth in 1..20)
        assertSame(KodiExpr.Unknown, node)
    }

    @Test
    fun theNumberOfRulesIsLimited() {
        val many = (1..100).joinToString("") { "<dependency type=\"visible\" setting=\"x$it\">1</dependency>" }
        val setting = one("<setting id=\"a\" type=\"boolean\"><dependencies>$many</dependencies></setting>")
        assertEquals(KodiSettingsParser.MAX_RULES, setting.rules.size)
    }

    // ---- flags, levels, odd input ---------------------------------------------------------------------------------------------

    @Test
    fun enableAndVisibleFlagsOfASetting() {
        val a = one("<setting id=\"a\" type=\"string\"><enable>false</enable><visible>false</visible></setting>")
        assertFalse(a.enabled)
        assertFalse(a.visible)
        val b = one("<setting id=\"a\" type=\"string\"/>")
        assertTrue(b.enabled)
        assertTrue(b.visible)
        val c = one("<setting id=\"a\" type=\"string\"><enable>maybe</enable></setting>")
        assertTrue(c.enabled)
    }

    @Test
    fun theLevelIsKeptInRange() {
        assertEquals(0, one("<setting id=\"a\" type=\"string\"/>").level)
        assertEquals(3, one("<setting id=\"a\" type=\"string\"><level>3</level></setting>").level)
        assertEquals(4, one("<setting id=\"a\" type=\"string\"><level>9</level></setting>").level)
        assertEquals(0, one("<setting id=\"a\" type=\"string\"><level>-2</level></setting>").level)
        assertEquals(0, one("<setting id=\"a\" type=\"string\"><level>high</level></setting>").level)
    }

    @Test
    fun choicesThatComeFromAProgramAreMarked() {
        val setting = one("<setting id=\"a\" type=\"string\"><constraints><options>script://plugin.video.test/list</options></constraints></setting>")
        assertTrue(setting.constraints.dynamicOptions)
        assertTrue(setting.constraints.options.isEmpty())
        val filtered = one("<setting id=\"a\" type=\"string\"><constraints><options filter=\"x\"/></constraints></setting>")
        assertTrue(filtered.constraints.dynamicOptions)
        val listed = one("<setting id=\"a\" type=\"string\"><constraints><options><option>x</option></options></constraints></setting>")
        assertFalse(listed.constraints.dynamicOptions)
    }

    @Test
    fun theConstraintsThatAreNotGivenHaveTheirDefaults() {
        val c = one("<setting id=\"a\" type=\"string\"/>").constraints
        assertSame(KodiConstraints.NONE, c)
        assertFalse(c.allowEmpty)
        assertTrue(c.writable)
        assertEquals("|", c.delimiter)
        val given = one("<setting id=\"a\" type=\"string\"><constraints><allowempty>true</allowempty><writable>false</writable><minimum>x</minimum></constraints></setting>").constraints
        assertTrue(given.allowEmpty)
        assertFalse(given.writable)
        assertNull(given.minimum)
    }

    @Test
    fun numbersThatAreNotNumbersAreNotTaken() {
        val c = one("<setting id=\"a\" type=\"number\"><constraints><minimum>NaN</minimum><maximum>Infinity</maximum><step>-Infinity</step></constraints></setting>").constraints
        assertNull(c.minimum)
        assertNull(c.maximum)
        assertNull(c.step)
        val ok = one("<setting id=\"a\" type=\"number\"><constraints><minimum> -1.5 </minimum></constraints></setting>").constraints
        assertEquals(-1.5, ok.minimum!!, 0.0)
    }

    @Test
    fun aParentThatIsNotAnIdIsNone() {
        assertNull(one("<setting id=\"a\" type=\"string\" parent=\"\"/>").parent)
        assertNull(one("<setting id=\"a\" type=\"string\" parent=\"has space\"/>").parent)
        assertEquals("p", one("<setting id=\"a\" type=\"string\" parent=\" p \"/>").parent)
    }

    @Test
    fun labelsAreTrimmedAndEmptyOnesAreNone() {
        assertNull(one("<setting id=\"a\" type=\"string\" label=\"   \"/>").label)
        assertEquals("30001", one("<setting id=\"a\" type=\"string\" label=\" 30001 \"/>").label?.raw)
    }

    @Test
    fun anOptionMayHaveAnEmptyValue() {
        val setting = one("<setting id=\"a\" type=\"string\"><constraints><options><option label=\"30001\"></option><option label=\"x\">y</option></options></constraints></setting>")
        assertEquals(listOf("", "y"), setting.constraints.options.map { it.value })
    }

    @Test
    fun sortOrders() {
        fun sort(s: String) = one("<setting id=\"a\" type=\"string\"><constraints><options sort=\"$s\"><option>x</option></options></constraints></setting>").constraints.sort
        assertEquals(KodiSort.DESCENDING, sort("descending"))
        assertEquals(KodiSort.NONE, sort("false"))
        assertEquals(KodiSort.NONE, sort(""))
    }

    @Test
    fun settingsDirectlyInACategoryGoToAGroupAtTheStart() {
        val xml = "<settings version=\"1\"><section id=\"s\"><category id=\"c\" label=\"1\">" +
            "<group id=\"g\"><setting id=\"in.group\" type=\"string\"/></group>" +
            "<setting id=\"loose\" type=\"string\"/></category></section></settings>"
        val schema = schemaOf(xml)
        val groups = schema.categories[0].groups
        assertEquals(2, groups.size)
        assertEquals("", groups[0].id)
        assertEquals(listOf("loose"), groups[0].settings.map { it.id })
        assertEquals(listOf("in.group"), groups[1].settings.map { it.id })
    }

    @Test
    fun severalSectionsAreJoined() {
        val xml = "<settings version=\"1\"><section id=\"s1\"><category id=\"c1\"/></section><section id=\"s2\"><category id=\"c2\"/></section></settings>"
        assertEquals(listOf("c1", "c2"), schemaOf(xml).categories.map { it.id })
    }

    // ---- what is left out -------------------------------------------------------------------------------------------------

    @Test
    fun settingsThatCannotBeUsedAreLeftOutAndCounted() {
        val schema = settings(
            "<setting type=\"string\"/>" +
                "<setting id=\"\" type=\"string\"/>" +
                "<setting id=\"no.type\"/>" +
                "<setting id=\"has space\" type=\"string\"/>" +
                "<setting id=\"ok\" type=\"string\"/>" +
                "<setting id=\"ok\" type=\"boolean\"/>"
        )
        assertEquals(listOf("ok"), schema.settings.keys.toList())
        assertEquals(KodiSettingType.STRING, schema["ok"]!!.type)
        assertEquals(5, schema.skipped)
    }

    @Test
    fun anIdThatIsTooLongIsNotUsed() {
        val schema = settings("<setting id=\"${"a".repeat(KodiSettingsParser.MAX_ID + 1)}\" type=\"string\"/><setting id=\"${"b".repeat(KodiSettingsParser.MAX_ID)}\" type=\"string\"/>")
        assertEquals(1, schema.settings.size)
        assertEquals(1, schema.skipped)
    }

    @Test
    fun theNumberOfSettingsIsLimited() {
        val many = (0 until KodiSettingsParser.MAX_SETTINGS + 10).joinToString("") { "<setting id=\"s$it\" type=\"string\"/>" }
        val schema = settings(many)
        assertEquals(KodiSettingsParser.MAX_SETTINGS, schema.settings.size)
        assertEquals(10, schema.skipped)
    }

    @Test
    fun theNumberOfCategoriesAndGroupsIsLimited() {
        val categories = (0 until KodiSettingsParser.MAX_CATEGORIES + 3).joinToString("") { "<category id=\"c$it\"/>" }
        val schema = schemaOf("<settings version=\"1\"><section id=\"s\">$categories</section></settings>")
        assertEquals(KodiSettingsParser.MAX_CATEGORIES, schema.categories.size)
        assertEquals(3, schema.skipped)

        val groups = (0 until KodiSettingsParser.MAX_GROUPS + 4).joinToString("") { "<group id=\"g$it\"><setting id=\"s$it\" type=\"string\"/></group>" }
        val g = schemaOf("<settings version=\"1\"><section id=\"s\"><category id=\"c\">$groups</category></section></settings>")
        assertEquals(KodiSettingsParser.MAX_GROUPS, g.categories[0].groups.size)
        assertEquals(KodiSettingsParser.MAX_GROUPS, g.settings.size)
        assertEquals(4, g.skipped)
    }

    @Test
    fun theNumberOfOptionsAndTheLengthOfTextsAreLimited() {
        val options = (0 until KodiSettingsParser.MAX_OPTIONS + 5).joinToString("") { "<option>o$it</option>" }
        val setting = one("<setting id=\"a\" type=\"string\"><constraints><options>$options</options></constraints></setting>")
        assertEquals(KodiSettingsParser.MAX_OPTIONS, setting.constraints.options.size)
        val longLabel = one("<setting id=\"a\" type=\"string\" label=\"${"x".repeat(10_000)}\"/>")
        assertEquals(KodiSettingsParser.MAX_TEXT, longLabel.label!!.raw.length)
    }

    // ---- the file as a whole ---------------------------------------------------------------------------------------------

    @Test
    fun theOldFormatIsRecognisedAndNotRead() {
        val legacy = "<settings><category label=\"General\"><setting id=\"a\" type=\"bool\" label=\"1\" default=\"true\"/></category></settings>"
        assertSame(KodiSettingsResult.Legacy, KodiSettingsParser.parse(legacy.toByteArray()))
        assertSame(KodiSettingsResult.Legacy, KodiSettingsParser.parse("<settings version=\"0\"/>".toByteArray()))
        assertTrue(KodiSettingsParser.parse("<settings version=\"1\"/>".toByteArray()) is KodiSettingsResult.Ok)
    }

    @Test
    fun aFileThatIsNotSettingsIsInvalid() {
        fun invalid(text: String): String {
            val result = KodiSettingsParser.parse(text.toByteArray())
            assertTrue("should be invalid: $text", result is KodiSettingsResult.Invalid)
            return (result as KodiSettingsResult.Invalid).reason
        }
        assertTrue(invalid("").contains("empty"))
        assertTrue(invalid("<addon/>").contains("not <settings>"))
        assertTrue(invalid("<settings version=\"1\"><category>").contains("not well-formed"))
        assertTrue(invalid("<!DOCTYPE settings [<!ENTITY x \"y\">]><settings version=\"1\">&x;</settings>").contains("DOCTYPE"))
        assertTrue(invalid("<settings version=\"1\">" + "x".repeat(KodiSettingsParser.MAX_BYTES) + "</settings>").contains("bigger"))
        assertTrue(invalid("<settings version=\"1\">" + "<a>".repeat(200) + "</settings>").contains("deeply"))
    }

    @Test
    fun theSettingsOfAnAddOnAreReadFromItsFolder() {
        val addon = temp.newFolder("plugin.video.test")
        assertSame(KodiSettingsResult.None, KodiSettingsParser.load(addon))
        val file = File(addon, "resources/settings.xml")
        file.parentFile.mkdirs()
        file.writeText(sample)
        val result = KodiSettingsParser.load(addon)
        assertTrue(result is KodiSettingsResult.Ok)
        assertEquals(7, (result as KodiSettingsResult.Ok).schema.settings.size)
    }

    @Test
    fun aSettingsFileThatIsTooBigIsNotRead() {
        val addon = temp.newFolder("plugin.video.big")
        val file = File(addon, "resources/settings.xml")
        file.parentFile.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(KodiSettingsParser.MAX_BYTES + 1L) }
        val result = KodiSettingsParser.load(addon)
        assertTrue(result is KodiSettingsResult.Invalid)
        assertNotNull((result as KodiSettingsResult.Invalid).reason)
    }

    // ---- labels --------------------------------------------------------------------------------------------------------------

    @Test
    fun labelsAreStringIdsOrText() {
        val table = KodiStringTable(
            "en_gb",
            mapOf(30001 to "[B]General[/B]", 30276 to ""),
            emptyMap()
        )
        assertEquals("General", KodiLabel("30001").text(table))
        assertEquals("fallback", KodiLabel("30999").text(table, "fallback"))
        assertEquals("", KodiLabel("30276").text(table, "fallback"))
        assertEquals("Literal text", KodiLabel("Literal text").text(table))
        assertEquals("Bold", KodiLabel("[B]Bold[/B]").text(table))
        assertNull(KodiLabel("Literal text").stringId)
        assertNull(KodiLabel("12 monkeys").stringId)
        assertNull(KodiLabel("1234567890").stringId)
        assertEquals(123456789, KodiLabel("123456789").stringId)
    }

    @Test
    fun anOptionWithoutALabelShowsItsValueEvenIfTheValueIsANumber() {
        val table = KodiStringTable("en_gb", mapOf(0 to "WRONG", 1 to "Yes"), emptyMap())
        assertEquals("0", KodiOption("0", null).text(table))
        assertEquals("Yes", KodiOption("1", KodiLabel("1")).text(table))
        assertEquals("fallback value", KodiOption("fallback value", KodiLabel("99999")).text(table))
    }
}
