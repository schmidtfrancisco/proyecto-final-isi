package ar.org.centroblancoynegro.gestion.evaluacion.us48;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-48 · Emitir manualmente cargos a un socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * emisión miran la base para confirmar qué quedó guardado.
 * Los meses se arman relativos al mes actual, así los tests no dependen del
 * día en que se corren. Hay períodos creados desde 14 meses atrás hasta 14
 * meses adelante.
 * La selección por defecto, el botón de confirmar y la previa que se
 * actualiza son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-48 · Emitir manualmente cargos a un socio")
class US48EmitirCargosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final Locale SPANISH = Locale.forLanguageTag("es");

    private static final String BLOCK_PERIOD = "us48_block_period";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    YearMonth thisMonth;

    long categoryAccount;

    long groupAccount;

    long otherAccount;

    /** Categoría de los socios de prueba, con cuota societaria de $8.500. */
    long cadete;

    long membershipConcept;

    long natacion;

    /** Natación · Pre-competitivo: se cobra los 12 meses, con cuenta propia. */
    long group;

    long generalConcept;

    long cadeteRate;

    long medioMes;

    long seguro;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name, payment_due_day) VALUES (1, 'Centro Blanco y Negro', 15) "
                + "ON CONFLICT (id) DO UPDATE SET payment_due_day = 15, special_price_default_category = NULL, "
                + "enrollment_concept_id = NULL");
        today = LocalDate.now(CLUB_ZONE);
        thisMonth = YearMonth.from(today);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 4800;

        for (int offset = -14; offset <= 14; offset++) {
            YearMonth ym = thisMonth.plusMonths(offset);
            jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)",
                    ym.getYear(), ym.getMonthValue(), Date.valueOf(ym.atDay(10)));
        }

        categoryAccount = createAccount("4.1.1.01.001", "Cuotas sociales");
        groupAccount = createAccount("4.1.2.06.001", "Natación escuela");
        otherAccount = createAccount("4.1.9.01.001", "Seguros");

        cadete = createCategory("Cadete", categoryAccount);
        membershipConcept = jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                        + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, cadete);
        price(membershipConcept, "8500.00", today.minusYears(1));

        natacion = createDiscipline("Natación", true);
        group = createGroup(natacion, "Pre-competitivo", groupAccount, allMonths());
        generalConcept = activityConcept(group, null, null, true, true);
        cadeteRate = activityConcept(group, cadete, "Cadete", false, true);
        medioMes = activityConcept(group, null, "Medio mes", false, true);
        price(generalConcept, "18000.00", today.minusYears(1));
        price(cadeteRate, "12000.00", today.minusYears(1));
        price(medioMes, "9000.00", today.minusYears(1));

        seguro = otherConcept("SEG", "Seguro deportivo", otherAccount, true);
        price(seguro, "3200.00", today.minusYears(1));
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE charges DROP CONSTRAINT IF EXISTS " + BLOCK_PERIOD);
    }

    // ------------------------------------------------------------------
    //  Qué se emite
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Emisión de un mes: se emiten la cuota societaria y el cargo de la actividad de ese período")
    void emisionDeUnMes() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(next), true, groups(enrollment, cadeteRate), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        List<Map<String, Object>> created = JsonPath.read(response.body(), "$");
        assertThat(created).extracting(c -> c.get("chargeType")).containsExactlyInAnyOrder("MEMBERSHIP", "ACTIVITY");
        assertThat(created).allSatisfy(c -> {
            assertThat(((Number) c.get("year")).intValue()).isEqualTo(next.getYear());
            assertThat(((Number) c.get("month")).intValue()).isEqualTo(next.getMonthValue());
        });
        assertThat(chargeRows(member)).hasSize(2);
        Map<String, Object> activity = chargeRow(member, "ACTIVITY", next);
        assertThat(((Number) activity.get("enrollment_id")).longValue()).isEqualTo(enrollment);
        assertThat(((Number) activity.get("concept_id")).longValue()).isEqualTo(cadeteRate);
        assertThat(((Number) chargeRow(member, "MEMBERSHIP", next).get("concept_id")).longValue())
                .isEqualTo(membershipConcept);
    }

    @Test
    @DisplayName("Emisión de un mes: también en un período que ya se generó")
    void emisionEnUnPeriodoGenerado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth month = thisMonth;
        jdbc.update("UPDATE billing_periods SET status = 'GENERATED', generated_at = now() WHERE year = ? AND month = ?",
                month.getYear(), month.getMonthValue());

        HttpResponse<String> response = staff.post(charges(member), request(List.of(month), true, "[]", List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(1);
    }

    @Test
    @DisplayName("Varios meses de una vez: se emiten los cargos de todos los períodos elegidos")
    void variosMesesDeUnaVez() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        List<YearMonth> months = List.of(thisMonth.plusMonths(1), thisMonth.plusMonths(2), thisMonth.plusMonths(3));

        HttpResponse<String> response = staff.post(charges(member),
                request(months, true, groups(enrollment, cadeteRate), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(6);
        for (YearMonth month : months) {
            chargeRow(member, "MEMBERSHIP", month);
            chargeRow(member, "ACTIVITY", month);
        }
    }

    @Test
    @DisplayName("Previa antes de confirmar: trae la cuota, los conceptos de sus grupos, los esporádicos y cada mes elegido")
    void previaAntesDeConfirmar() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);

        String body = preview(member, thisMonth.minusMonths(1), thisMonth.plusMonths(1));

        assertThat(((Number) JsonPath.read(body, "$.membership.concept.id")).longValue()).isEqualTo(membershipConcept);
        assertThat(new BigDecimal(JsonPath.read(body, "$.membership.concept.currentPrice").toString()))
                .isEqualByComparingTo("8500.00");
        assertThat(((Number) JsonPath.read(body, "$.groups[0].enrollmentId")).longValue()).isEqualTo(enrollment);
        assertThat(((Number) JsonPath.read(body, "$.groups[0].group.id")).longValue()).isEqualTo(group);
        List<Map<String, Object>> concepts = JsonPath.read(body, "$.groups[0].concepts");
        assertThat(concepts).extracting(c -> ((Number) c.get("id")).longValue())
                .containsExactlyInAnyOrder(generalConcept, cadeteRate, medioMes);
        assertThat(new BigDecimal(byId(concepts, medioMes).get("currentPrice").toString())).isEqualByComparingTo("9000.00");
        List<Map<String, Object>> others = JsonPath.read(body, "$.others");
        assertThat(others).extracting(c -> ((Number) c.get("id")).longValue()).containsExactly(seguro);
        List<Map<String, Object>> periods = JsonPath.read(body, "$.periods");
        assertThat(periods).hasSize(2);
        assertThat(periods).extracting(p -> p.get("isPastDue")).containsExactlyInAnyOrder(true, false);
    }

    @Test
    @DisplayName("Precio del día: un mes pasado sale con el precio vigente hoy, no con el de ese mes ni con un aumento futuro")
    void precioDelDia() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(12).atDay(1), null, null);
        long priced = activityConcept(group, null, "Pileta libre", false, true);
        price(priced, "15000.00", today.minusMonths(6));
        price(priced, "16500.00", today.minusDays(1));
        price(priced, "21000.00", today.plusMonths(1));
        YearMonth past = thisMonth.minusMonths(4);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(past), false, groups(enrollment, priced), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(new BigDecimal(chargeRow(member, "ACTIVITY", past).get("amount").toString()))
                .isEqualByComparingTo("16500.00");
    }

    @Test
    @DisplayName("Con qué datos sale: concepto y período en la descripción, cuenta del grupo, de la categoría o del esporádico, y a nombre del socio mayor")
    void conQueDatosSale() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long person = personOf(member);
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(next), true, groups(enrollment, cadeteRate), List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> activity = chargeRow(member, "ACTIVITY", next);
        assertThat((String) activity.get("description")).contains("Pre-competitivo", "Cadete", String.valueOf(next.getYear()))
                .containsIgnoringCase(monthName(next));
        assertThat(((Number) activity.get("income_account_id")).longValue()).isEqualTo(groupAccount);
        assertThat(new BigDecimal(activity.get("amount").toString())).isEqualByComparingTo("12000.00");
        Map<String, Object> membership = chargeRow(member, "MEMBERSHIP", next);
        assertThat((String) membership.get("description")).contains("Cadete", String.valueOf(next.getYear()))
                .containsIgnoringCase(monthName(next));
        assertThat(((Number) membership.get("income_account_id")).longValue()).isEqualTo(categoryAccount);
        Map<String, Object> other = chargeRow(member, "OTHER", next);
        assertThat((String) other.get("description")).contains("Seguro deportivo", String.valueOf(next.getYear()))
                .containsIgnoringCase(monthName(next));
        assertThat(((Number) other.get("income_account_id")).longValue()).isEqualTo(otherAccount);
        assertThat(chargeRows(member)).allSatisfy(c ->
                assertThat(((Number) c.get("billed_to_person_id")).longValue()).isEqualTo(person));

        List<Map<String, Object>> created = JsonPath.read(response.body(), "$");
        Map<String, Object> createdActivity = created.stream().filter(c -> "ACTIVITY".equals(c.get("chargeType")))
                .findFirst().orElseThrow();
        assertThat(createdActivity.get("description")).isEqualTo(activity.get("description"));
        assertThat(((Number) createdActivity.get("incomeAccountId")).longValue()).isEqualTo(groupAccount);
        assertThat(((Number) createdActivity.get("billedToPersonId")).longValue()).isEqualTo(person);
    }

    @Test
    @DisplayName("Con qué datos sale: los cargos de un socio menor quedan a nombre de su responsable primario")
    void socioMenorAResponsablePrimario() {
        long member = createMember("Tomás", "Domínguez", today.minusYears(12));
        long secondary = createPerson("Marcelo", "Domínguez");
        long primary = createPerson("Gabriela", "Bianchi");
        guardian(member, secondary, false);
        guardian(member, primary, true);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2).allSatisfy(c ->
                assertThat(((Number) c.get("billed_to_person_id")).longValue()).isEqualTo(primary));
    }

    @Test
    @DisplayName("Estado inicial y sin cobro: los cargos quedan pendientes y no se registra ningún pago")
    void estadoInicialSinCobro() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        int paymentsBefore = count("payments");

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).allSatisfy(c -> {
            assertThat(c.get("status").toString()).isEqualTo("PENDING");
            assertThat(c.get("payment_id")).isNull();
        });
        assertThat(count("payments")).isEqualTo(paymentsBefore);
    }

    // ------------------------------------------------------------------
    //  Qué conceptos se emiten
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Conceptos del socio: solo los grupos con inscripción vigente (también con baja programada) y los esporádicos activos")
    void conceptosDelSocio() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long scheduled = enroll(member, group, thisMonth.minusMonths(6).atDay(1), today.plusDays(20), null);
        long voley = createGroup(createDiscipline("Vóley", true), "Sub-14", groupAccount, allMonths());
        price(activityConcept(voley, null, null, true, true), "11000.00", today.minusYears(1));
        enroll(member, voley, thisMonth.minusMonths(12).atDay(1), today.minusMonths(1), null); // cerrada
        long other = createGroup(natacion, "Escuelita", groupAccount, allMonths());
        price(activityConcept(other, null, null, true, true), "10000.00", today.minusYears(1)); // no está inscripta
        price(otherConcept("REP", "Reposición de carnet", otherAccount, false), "1500.00", today.minusYears(1));

        String body = preview(member, thisMonth.plusMonths(1));

        List<Map<String, Object>> groups = JsonPath.read(body, "$.groups");
        assertThat(groups).extracting(g -> ((Number) g.get("enrollmentId")).longValue()).containsExactly(scheduled);
        assertThat((List<Integer>) JsonPath.read(body, "$.others[*].id")).containsExactly((int) seguro);
    }

    @Test
    @DisplayName("Otros conceptos del grupo: se puede emitir la media cuota en lugar del que le correspondería")
    void otrosConceptosDelGrupo() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(next), false, groups(enrollment, medioMes), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> activity = chargeRow(member, "ACTIVITY", next);
        assertThat(((Number) activity.get("concept_id")).longValue()).isEqualTo(medioMes);
        assertThat(new BigDecimal(activity.get("amount").toString())).isEqualByComparingTo("9000.00");
    }

    @Test
    @DisplayName("Concepto propuesto: la tarifa fija de la inscripción; si no, la de su categoría; si no, la general")
    void conceptoPropuesto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long withRate = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        long voley = createGroup(createDiscipline("Vóley", true), "Sub-14", groupAccount, allMonths());
        long voleyGeneral = activityConcept(voley, null, null, true, true);
        price(voleyGeneral, "11000.00", today.minusYears(1));
        long withDefault = enroll(member, voley, thisMonth.minusMonths(6).atDay(1), null, null);
        long tenis = createGroup(createDiscipline("Tenis", true), "Iniciación", groupAccount, allMonths());
        price(activityConcept(tenis, null, null, true, true), "13000.00", today.minusYears(1));
        price(activityConcept(tenis, cadete, "Cadete", false, true), "9000.00", today.minusYears(1));
        long tenisFixed = activityConcept(tenis, null, "Medio mes", false, true);
        price(tenisFixed, "6500.00", today.minusYears(1));
        long withFixed = enroll(member, tenis, thisMonth.minusMonths(6).atDay(1), null, tenisFixed);

        List<Map<String, Object>> groups = JsonPath.read(preview(member, thisMonth.plusMonths(1)), "$.groups");

        assertThat(proposed(groups, withRate)).isEqualTo(cadeteRate);
        assertThat(proposed(groups, withDefault)).isEqualTo(voleyGeneral);
        assertThat(proposed(groups, withFixed)).isEqualTo(tenisFixed);
    }

    @Test
    @DisplayName("Excluir un concepto: sin la cuota societaria, solo se emiten los demás en todos los meses")
    void excluirUnConcepto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1), thisMonth.plusMonths(2)), false,
                        groups(enrollment, cadeteRate), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2)
                .allSatisfy(c -> assertThat(c.get("charge_type").toString()).isEqualTo("ACTIVITY"));
    }

    @Test
    @DisplayName("Nada seleccionado: sin ningún concepto responde NOTHING_TO_ISSUE")
    void nadaSeleccionado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));

        Errors.verify(staff.post(charges(member), request(List.of(thisMonth.plusMonths(1)), false, "[]", List.of(), null)),
                409, "NOTHING_TO_ISSUE");

        assertThat(chargeRows(member)).isEmpty();
    }

    @Test
    @DisplayName("Mes en que el grupo no se cobra: la previa lo marca y la actividad se omite ese mes; la cuota sale igual")
    void mesEnQueElGrupoNoSeCobra() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth notBilled = thisMonth.plusMonths(1);
        YearMonth billed = thisMonth.plusMonths(2);
        jdbc.update("DELETE FROM group_billing_months WHERE discipline_group_id = ? AND month = ?",
                group, notBilled.getMonthValue());
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);

        String body = preview(member, notBilled, billed);
        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(notBilled, billed), true, groups(enrollment, cadeteRate), List.of(), null));

        assertThat(unavailable(body, notBilled)).anySatisfy(u -> {
            assertThat(u.get("chargeType")).isEqualTo("ACTIVITY");
            assertThat(((Number) u.get("enrollmentId")).longValue()).isEqualTo(enrollment);
            assertThat(u.get("reason")).isEqualTo("NOT_BILLED_MONTH");
        });
        assertThat(unavailable(body, billed)).isEmpty();
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(3);
        chargeRow(member, "MEMBERSHIP", notBilled);
        chargeRow(member, "ACTIVITY", billed);
    }

    @Test
    @DisplayName("Meses fuera de la inscripción: no se emite antes del mes de inscripción ni después del mes de la baja programada")
    void mesesFueraDeLaInscripcion() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth enrolledMonth = thisMonth.minusMonths(1);
        YearMonth endMonth = thisMonth.plusMonths(1);
        long enrollment = enroll(member, group, enrolledMonth.atDay(15), endMonth.atDay(15), null); // baja programada
        List<YearMonth> months = List.of(enrolledMonth.minusMonths(1), enrolledMonth, endMonth, endMonth.plusMonths(1));

        String body = preview(member, months.toArray(YearMonth[]::new));
        HttpResponse<String> response = staff.post(charges(member),
                request(months, false, groups(enrollment, cadeteRate), List.of(), null));

        assertThat(unavailable(body, enrolledMonth.minusMonths(1)))
                .anySatisfy(u -> assertThat(u.get("reason")).isEqualTo("OUTSIDE_ENROLLMENT"));
        assertThat(unavailable(body, endMonth.plusMonths(1)))
                .anySatisfy(u -> assertThat(u.get("reason")).isEqualTo("OUTSIDE_ENROLLMENT"));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).extracting(c -> ((Number) c.get("billing_period_id")).longValue())
                .containsExactlyInAnyOrder(periodId(enrolledMonth), periodId(endMonth));
    }

    @Test
    @DisplayName("Conceptos inactivos: no se ofrecen en la previa y al emitirlos responde CONCEPT_INACTIVE")
    void conceptosInactivos() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        long inactive = activityConcept(group, null, "Pileta libre", false, false);
        price(inactive, "5000.00", today.minusYears(1));
        long inactiveOther = otherConcept("REP", "Reposición de carnet", otherAccount, false);
        price(inactiveOther, "1500.00", today.minusYears(1));
        YearMonth next = thisMonth.plusMonths(1);

        String body = preview(member, next);
        HttpResponse<String> groupResponse = staff.post(charges(member),
                request(List.of(next), true, groups(enrollment, inactive), List.of(), null));
        HttpResponse<String> otherResponse = staff.post(charges(member),
                request(List.of(next), true, "[]", List.of(inactiveOther), null));

        assertThat((List<Integer>) JsonPath.read(body, "$.groups[0].concepts[*].id")).doesNotContain((int) inactive);
        assertThat((List<Integer>) JsonPath.read(body, "$.others[*].id")).doesNotContain((int) inactiveOther);
        Errors.verify(groupResponse, 409, "CONCEPT_INACTIVE");
        assertThat(((Number) JsonPath.read(groupResponse.body(), "$.details.conceptId")).longValue()).isEqualTo(inactive);
        Errors.verify(otherResponse, 409, "CONCEPT_INACTIVE");
        assertThat(chargeRows(member)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Vencimiento
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Vencimiento propio: se aplica solo a los meses ya vencidos; los demás quedan sin vencimiento propio")
    void vencimientoPropio() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth pastDue = thisMonth.minusMonths(2);
        YearMonth upcoming = thisMonth.plusMonths(1);
        LocalDate own = today.plusDays(10);

        String body = preview(member, pastDue, upcoming);
        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(pastDue, upcoming), true, "[]", List.of(), own));

        assertThat(period(body, pastDue).get("isPastDue")).isEqualTo(true);
        assertThat(period(body, upcoming).get("isPastDue")).isEqualTo(false);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRow(member, "MEMBERSHIP", pastDue).get("due_date").toString()).isEqualTo(own.toString());
        assertThat(chargeRow(member, "MEMBERSHIP", upcoming).get("due_date")).isNull();
    }

    @Test
    @DisplayName("Vencimiento propuesto: es el día de vencimiento del club en el mes siguiente al actual")
    void vencimientoPropuesto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));

        String body = preview(member, thisMonth.minusMonths(2));

        assertThat((String) JsonPath.read(body, "$.proposedDueDate"))
                .isEqualTo(thisMonth.plusMonths(1).atDay(15).toString());
    }

    @Test
    @DisplayName("Sin vencimiento propio: sin meses vencidos, los cargos quedan sin vencimiento propio aunque se mande uno")
    void sinVencimientoPropio() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth upcoming = thisMonth.plusMonths(2);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(upcoming), true, "[]", List.of(seguro), today.plusDays(10)));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2).allSatisfy(c -> assertThat(c.get("due_date")).isNull());
    }

    // ------------------------------------------------------------------
    //  Cargos esporádicos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Emitir un esporádico: sale sin inscripción, con su precio")
    void emitirUnEsporadico() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> response = staff.post(charges(member), request(List.of(next), false, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> other = chargeRow(member, "OTHER", next);
        assertThat(other.get("enrollment_id")).isNull();
        assertThat(((Number) other.get("concept_id")).longValue()).isEqualTo(seguro);
        assertThat(new BigDecimal(other.get("amount").toString())).isEqualByComparingTo("3200.00");
    }

    @Test
    @DisplayName("Varios en el mismo mes: con un esporádico ya emitido en el período, se emite otro igual")
    void variosEnElMismoMes() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth next = thisMonth.plusMonths(1);
        insertCharge(member, next, "OTHER", null, seguro, "PENDING");

        HttpResponse<String> response = staff.post(charges(member), request(List.of(next), false, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2);
    }

    @Test
    @DisplayName("Sin mirar los meses de cobro: un esporádico sale en un mes en que el grupo del socio no se cobra")
    void esporadicoSinMirarMesesDeCobro() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth notBilled = thisMonth.plusMonths(1);
        jdbc.update("DELETE FROM group_billing_months WHERE discipline_group_id = ? AND month = ?",
                group, notBilled.getMonthValue());
        enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(notBilled), false, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isEqualTo(201);
        chargeRow(member, "OTHER", notBilled);
    }

    // ------------------------------------------------------------------
    //  Qué se rechaza
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Período de un año sin abrir: el año no tiene períodos y responde YEAR_NOT_OPEN con el año")
    void periodoDeUnAnioSinAbrir() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth closedYear = thisMonth.plusMonths(30);

        HttpResponse<String> periods = staff.get("/api/billing-periods?year=" + closedYear.getYear());
        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1), closedYear), true, "[]", List.of(), null));

        assertThat(periods.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(periods.body(), "$")).isEmpty();
        Errors.verify(response, 409, "YEAR_NOT_OPEN");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(closedYear.getYear());
        assertThat(chargeRows(member)).isEmpty();
    }

    @Test
    @DisplayName("Períodos del año: el listado trae los meses creados con su vencimiento y su estado")
    void periodosDelAnio() {
        YearMonth next = thisMonth.plusMonths(1);

        List<Map<String, Object>> periods = JsonPath.read(
                staff.get("/api/billing-periods?year=" + next.getYear()).body(), "$");

        Map<String, Object> found = periods.stream()
                .filter(p -> ((Number) p.get("month")).intValue() == next.getMonthValue()).findFirst().orElseThrow();
        assertThat(found.get("dueDate")).isEqualTo(next.atDay(10).toString());
        assertThat(found.get("status")).isEqualTo("OPEN");
    }

    @Test
    @DisplayName("Socio dado de baja: responde MEMBER_INACTIVE y no se emite nada")
    void socioDadoDeBaja() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = ? WHERE id = ?", Date.valueOf(today), member);

        Errors.verify(staff.post(charges(member), request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null)),
                409, "MEMBER_INACTIVE");

        assertThat(chargeRows(member)).isEmpty();
    }

    @Test
    @DisplayName("Falta un dato para facturar: sin precio, sin cuenta o menor sin responsable primario, se rechaza todo con MISSING_BILLING_DATA")
    void faltaUnDatoParaFacturar() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        long noPrice = activityConcept(group, null, "Pileta libre", false, true);
        long noAccountGroup = createGroup(createDiscipline("Vóley", true), "Sub-14", null, allMonths());
        long noAccountConcept = activityConcept(noAccountGroup, null, null, true, true);
        price(noAccountConcept, "11000.00", today.minusYears(1));
        long voley = enroll(member, noAccountGroup, thisMonth.minusMonths(6).atDay(1), null, null);
        long minor = createMember("Tomás", "Domínguez", today.minusYears(12));
        guardian(minor, createPerson("Marcelo", "Domínguez"), false);
        List<YearMonth> months = List.of(thisMonth.plusMonths(1), thisMonth.plusMonths(2));

        HttpResponse<String> noPriceResponse = staff.post(charges(member),
                request(months, true, groups(enrollment, noPrice), List.of(), null));
        HttpResponse<String> noAccountResponse = staff.post(charges(member),
                request(months, true, groups(voley, noAccountConcept), List.of(), null));
        HttpResponse<String> noGuardianResponse = staff.post(charges(minor), request(months, true, "[]", List.of(), null));

        Errors.verify(noPriceResponse, 409, "MISSING_BILLING_DATA");
        assertThat(missing(noPriceResponse)).anySatisfy(m -> {
            assertThat(m.get("reason")).isEqualTo("NO_PRICE");
            assertThat(((Number) m.get("conceptId")).longValue()).isEqualTo(noPrice);
        });
        Errors.verify(noAccountResponse, 409, "MISSING_BILLING_DATA");
        assertThat(missing(noAccountResponse)).anySatisfy(m -> {
            assertThat(m.get("reason")).isEqualTo("NO_ACCOUNT");
            assertThat(((Number) m.get("conceptId")).longValue()).isEqualTo(noAccountConcept);
        });
        Errors.verify(noGuardianResponse, 409, "MISSING_BILLING_DATA");
        assertThat(missing(noGuardianResponse)).anySatisfy(m -> assertThat(m.get("reason")).isEqualTo("NO_GUARDIAN"));
        assertThat(count("charges")).isZero();
    }

    @Test
    @DisplayName("Faltantes solo de lo seleccionado: la cuota se emite aunque a la actividad no seleccionada le falte el precio")
    void faltantesSoloDeLoSeleccionado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long voley = createGroup(createDiscipline("Vóley", true), "Sub-14", groupAccount, allMonths());
        activityConcept(voley, null, null, true, true); // sin precio
        enroll(member, voley, thisMonth.minusMonths(6).atDay(1), null, null);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(1);
    }

    @Test
    @DisplayName("Precio cero: un concepto con precio vigente cero responde ZERO_PRICE")
    void precioCero() {
        long vitalicio = createCategory("Vitalicio", categoryAccount);
        long free = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, vitalicio);
        price(free, "0.00", today.minusYears(1));
        long member = createMember("Alberto", "Ferreyra", LocalDate.of(1950, 1, 1));
        jdbc.update("UPDATE members SET member_category_id = ? WHERE id = ?", vitalicio, member);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null));

        Errors.verify(response, 409, "ZERO_PRICE");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.conceptId")).longValue()).isEqualTo(free);
        assertThat(chargeRows(member)).isEmpty();
    }

    @Test
    @DisplayName("Cargo ya emitido: la previa lo marca y al emitir ese mes se omite; los demás meses salen")
    void cargoYaEmitido() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth issued = thisMonth.plusMonths(1);
        YearMonth free = thisMonth.plusMonths(2);
        insertCharge(member, issued, "MEMBERSHIP", null, membershipConcept, "PENDING");

        String body = preview(member, issued, free);
        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(issued, free), true, "[]", List.of(), null));

        assertThat(unavailable(body, issued)).anySatisfy(u -> {
            assertThat(u.get("chargeType")).isEqualTo("MEMBERSHIP");
            assertThat(u.get("reason")).isEqualTo("ALREADY_ISSUED");
        });
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2);
        chargeRow(member, "MEMBERSHIP", free);
    }

    @Test
    @DisplayName("Cargo ya emitido: si todo lo elegido ya está emitido, responde NOTHING_TO_ISSUE")
    void todoYaEmitido() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth issued = thisMonth.plusMonths(1);
        insertCharge(member, issued, "MEMBERSHIP", null, membershipConcept, "PENDING");

        Errors.verify(staff.post(charges(member), request(List.of(issued), true, "[]", List.of(), null)),
                409, "NOTHING_TO_ISSUE");
        assertThat(chargeRows(member)).hasSize(1);
    }

    @Test
    @DisplayName("Otro concepto del mismo grupo: con un cargo de ese grupo en el mes, la media cuota se omite, también con otra inscripción")
    void otroConceptoDelMismoGrupo() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth month = thisMonth;
        long closed = enroll(member, group, thisMonth.minusMonths(6).atDay(1), today.minusDays(1).isBefore(month.atDay(1))
                ? month.atDay(1) : today.minusDays(1), null);
        long current = enroll(member, group, today, null, null);
        insertCharge(member, month, "ACTIVITY", closed, generalConcept, "PENDING");
        YearMonth next = thisMonth.plusMonths(1);

        String body = preview(member, month, next);
        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(month, next), false, groups(current, medioMes), List.of(), null));

        assertThat(unavailable(body, month)).anySatisfy(u -> assertThat(u.get("reason")).isEqualTo("ALREADY_ISSUED"));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).hasSize(2);
        assertThat(((Number) chargeRow(member, "ACTIVITY", next).get("enrollment_id")).longValue()).isEqualTo(current);
    }

    @Test
    @DisplayName("Cargo anulado: con la cuota de un mes anulada, se puede volver a emitir")
    void cargoAnulado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth month = thisMonth.plusMonths(1);
        insertCharge(member, month, "MEMBERSHIP", null, membershipConcept, "CANCELLED");

        HttpResponse<String> response = staff.post(charges(member), request(List.of(month), true, "[]", List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(member)).extracting(c -> c.get("status").toString())
                .containsExactlyInAnyOrder("CANCELLED", "PENDING");
    }

    @Test
    @DisplayName("Antes de su ingreso al club: un mes anterior al de ingreso responde BEFORE_MEMBER_JOINED; el mismo mes se acepta")
    void antesDeSuIngresoAlClub() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        LocalDate joined = thisMonth.minusMonths(2).atDay(20);
        jdbc.update("UPDATE members SET joined_on = ? WHERE id = ?", Date.valueOf(joined), member);

        HttpResponse<String> before = staff.post(charges(member),
                request(List.of(thisMonth.minusMonths(3), thisMonth.minusMonths(2)), true, "[]", List.of(), null));

        Errors.verify(before, 409, "BEFORE_MEMBER_JOINED");
        assertThat((String) JsonPath.read(before.body(), "$.details.joinedOn")).isEqualTo(joined.toString());
        assertThat(chargeRows(member)).isEmpty();
        assertThat(staff.post(charges(member), request(List.of(thisMonth.minusMonths(2)), true, "[]", List.of(), null))
                .statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Atomicidad: si la emisión falla en el segundo mes, no queda ningún cargo del primero")
    void atomicidad() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth first = thisMonth.plusMonths(1);
        YearMonth second = thisMonth.plusMonths(2);
        jdbc.execute("ALTER TABLE charges ADD CONSTRAINT " + BLOCK_PERIOD + " CHECK (billing_period_id <> "
                + periodId(second) + ") NOT VALID");

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(first, second), true, "[]", List.of(seguro), null));

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(count("charges")).isZero();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ningún otro socio: solo se emiten cargos del socio elegido, aunque otro esté en el mismo grupo")
    void ningunOtroSocio() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long other = createMember("Luis", "Medina", LocalDate.of(1988, 5, 1));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        enroll(other, group, thisMonth.minusMonths(6).atDay(1), null, null);

        HttpResponse<String> response = staff.post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, groups(enrollment, cadeteRate), List.of(), null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRows(other)).isEmpty();
        assertThat(count("charges")).isEqualTo(2);
    }

    @Test
    @DisplayName("El período sigue sin generar: emitir no cambia el estado ni la fecha de generación del período")
    void elPeriodoSigueSinGenerar() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        YearMonth next = thisMonth.plusMonths(1);

        assertThat(staff.post(charges(member), request(List.of(next), true, "[]", List.of(), null)).statusCode())
                .isEqualTo(201);

        Map<String, Object> period = jdbc.queryForMap("SELECT status::text AS status, generated_at FROM billing_periods "
                + "WHERE year = ? AND month = ?", next.getYear(), next.getMonthValue());
        assertThat(period.get("status")).isEqualTo("OPEN");
        assertThat(period.get("generated_at")).isNull();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede emitir ni ver la previa, el administrador sí")
    void soloSecretariaYAdministrador() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        String body = request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null);
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(accountant.post(charges(member), body), 403, "FORBIDDEN");
        Errors.verify(accountant.get(charges(member) + "/preview?periods=" + thisMonth.plusMonths(1)), 403, "FORBIDDEN");
        assertThat(chargeRows(member)).isEmpty();
        assertThat(loggedIn("admin@gmail.com").post(charges(member), body).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Datos inválidos: sin meses, o con una inscripción o un concepto que no son del socio, responde VALIDATION_ERROR")
    void datosInvalidos() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));
        long other = createMember("Luis", "Medina", LocalDate.of(1988, 5, 1));
        long enrollment = enroll(member, group, thisMonth.minusMonths(6).atDay(1), null, null);
        long othersEnrollment = enroll(other, group, thisMonth.minusMonths(6).atDay(1), null, null);
        long voley = createGroup(createDiscipline("Vóley", true), "Sub-14", groupAccount, allMonths());
        long voleyConcept = activityConcept(voley, null, null, true, true);
        price(voleyConcept, "11000.00", today.minusYears(1));
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> noMonths = staff.post(charges(member), request(List.of(), true, "[]", List.of(), null));
        HttpResponse<String> foreignEnrollment = staff.post(charges(member),
                request(List.of(next), false, groups(othersEnrollment, cadeteRate), List.of(), null));
        HttpResponse<String> foreignConcept = staff.post(charges(member),
                request(List.of(next), false, groups(enrollment, voleyConcept), List.of(), null));
        HttpResponse<String> notOther = staff.post(charges(member),
                request(List.of(next), false, "[]", List.of(medioMes), null));

        Errors.verify(noMonths, 400, "VALIDATION_ERROR");
        Errors.verify(foreignEnrollment, 400, "VALIDATION_ERROR");
        Errors.verify(foreignConcept, 400, "VALIDATION_ERROR");
        Errors.verify(notOther, 400, "VALIDATION_ERROR");
        assertThat(count("charges")).isZero();
    }

    @Test
    @DisplayName("Socio inexistente: la previa y la emisión responden MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.post(charges(9999), request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null)),
                404, "MEMBER_NOT_FOUND");
        Errors.verify(staff.get(charges(9999) + "/preview?periods=" + thisMonth.plusMonths(1)), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la emisión responde 401 UNAUTHENTICATED y no se emite nada")
    void sinSesion() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14));

        Errors.verify(new Client(port).post(charges(member),
                request(List.of(thisMonth.plusMonths(1)), true, "[]", List.of(), null)), 401, "UNAUTHENTICATED");
        assertThat(count("charges")).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String charges(long memberId) {
        return "/api/members/" + memberId + "/charges";
    }

    private String preview(long memberId, YearMonth... months) {
        String periods = Stream.of(months).map(YearMonth::toString).collect(Collectors.joining(","));
        HttpResponse<String> response = staff.get(charges(memberId) + "/preview?periods=" + periods);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private static String request(List<YearMonth> months, boolean membership, String groups, List<Long> others,
                                  LocalDate dueDate) {
        String periods = months.stream().map(m -> "{\"year\": " + m.getYear() + ", \"month\": " + m.getMonthValue() + "}")
                .collect(Collectors.joining(", ", "[", "]"));
        String otherIds = others.stream().map(String::valueOf).collect(Collectors.joining(", ", "[", "]"));
        return "{\"periods\": " + periods + ", \"membership\": " + membership + ", \"groups\": " + groups
                + ", \"otherConceptIds\": " + otherIds + ", \"dueDate\": "
                + (dueDate == null ? "null" : "\"" + dueDate + "\"") + "}";
    }

    private static String groups(long enrollmentId, long conceptId) {
        return "[{\"enrollmentId\": " + enrollmentId + ", \"conceptId\": " + conceptId + "}]";
    }

    private static String monthName(YearMonth month) {
        return month.getMonth().getDisplayName(TextStyle.FULL_STANDALONE, SPANISH);
    }

    private static List<Integer> allMonths() {
        return List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    }

    private Map<String, Object> period(String previewBody, YearMonth month) {
        List<Map<String, Object>> periods = JsonPath.read(previewBody, "$.periods");
        return periods.stream().filter(p -> ((Number) p.get("year")).intValue() == month.getYear()
                && ((Number) p.get("month")).intValue() == month.getMonthValue()).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> unavailable(String previewBody, YearMonth month) {
        return (List<Map<String, Object>>) period(previewBody, month).get("unavailable");
    }

    private static long proposed(List<Map<String, Object>> groups, long enrollmentId) {
        return groups.stream().filter(g -> ((Number) g.get("enrollmentId")).longValue() == enrollmentId)
                .map(g -> ((Number) g.get("proposedConceptId")).longValue()).findFirst().orElseThrow();
    }

    private static List<Map<String, Object>> missing(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.missing");
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el elemento %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private List<Map<String, Object>> chargeRows(long memberId) {
        return jdbc.queryForList("SELECT c.*, c.charge_type::text AS charge_type, c.status::text AS status "
                + "FROM charges c WHERE member_id = ?", memberId);
    }

    private Map<String, Object> chargeRow(long memberId, String type, YearMonth month) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.*, c.charge_type::text AS charge_type, c.status::text AS status FROM charges c "
                        + "JOIN billing_periods bp ON bp.id = c.billing_period_id "
                        + "WHERE c.member_id = ? AND c.charge_type::text = ? AND bp.year = ? AND bp.month = ? "
                        + "AND c.status <> 'CANCELLED'",
                memberId, type, month.getYear(), month.getMonthValue());
        assertThat(rows).as("el cargo %s de %s", type, month).hasSize(1);
        return rows.get(0);
    }

    private long periodId(YearMonth month) {
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /** Un cargo ya existente, pendiente o anulado. */
    private void insertCharge(long memberId, YearMonth month, String type, Long enrollmentId, long conceptId,
                              String status) {
        boolean cancelled = "CANCELLED".equals(status);
        jdbc.update("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, enrollment_id, "
                        + "concept_id, description, amount, income_account_id, status, cancelled_on, cancelled_reason) "
                        + "VALUES (?, ?, ?, ?::charge_type, ?, ?, 'Cargo previo', 1000, ?, ?::charge_status, ?, ?)",
                periodId(month), memberId, personOf(memberId), type, enrollmentId, conceptId, categoryAccount,
                cancelled ? "CANCELLED" : "PENDING", cancelled ? Date.valueOf(today) : null,
                cancelled ? "Prueba" : null);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private long createAccount(String numberCode, String name) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, 'INCOME', true, true) RETURNING id", Long.class, numberCode, name);
    }

    private long createCategory(String name, long accountId) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES (?, true, ?) RETURNING id", Long.class, name, accountId);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', ?) "
                        + "RETURNING id", Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, Long accountId, List<Integer> months) {
        long id = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                + "VALUES (?, ?, true, ?) RETURNING id", Long.class, disciplineId, name, accountId);
        for (int month : months) {
            jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, ?)", id, month);
        }
        return id;
    }

    private long activityConcept(long groupId, Long categoryId, String name, boolean isDefault, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, discipline_group_id, member_category_id, name, is_default, "
                        + "is_active) VALUES ('ACTIVITY', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, groupId, categoryId, name, isDefault, active);
    }

    private long otherConcept(String code, String name, long accountId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, code, name, income_account_id, is_active) "
                        + "VALUES ('OTHER', ?, ?, ?, ?) RETURNING id", Long.class, code, name, accountId, active);
    }

    private void price(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                conceptId, new BigDecimal(amount), Date.valueOf(validFrom));
    }

    private long createPerson(String firstName, String lastName) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1980-01-01') RETURNING id", Long.class, firstName, lastName);
    }

    private long createMember(String firstName, String lastName, LocalDate birthDate) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, Date.valueOf(birthDate));
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, cadete);
    }

    private void guardian(long memberId, long personId, boolean primary) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                + "VALUES (?, ?, 'Padre', ?)", memberId, personId, primary);
    }

    private long enroll(long memberId, long groupId, LocalDate enrolledOn, LocalDate endedOn, Long conceptId) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on, concept_id) "
                        + "VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn),
                endedOn == null ? null : Date.valueOf(endedOn), conceptId);
    }
}
