package ar.org.centroblancoynegro.gestion.evaluacion.us44;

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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-44 · Generar cargos del mes.
 *
 * Son de caja negra: socios, categorías, grupos, conceptos, precios e
 * inscripciones se cargan con SQL directo; la generación se pide por HTTP y
 * los cargos se leen de la base. Casi todos generan el mes en curso del club
 * (America/Argentina/Buenos_Aires). Los períodos existen desde tres meses
 * antes hasta el mes siguiente, con vencimiento el día 10.
 *
 * Datos base:
 *   Categorías: Activo (18 años o más, cuota $15.000) y Cadete (12 a 17, cuota $9.500).
 *   Vóley · Sub-14, que cobra todos los meses: general $18.000, tarifa Cadete $12.000
 *   y «Medio mes» $9.000.
 *
 * Elegir el período, la confirmación y el resultado en pantalla van en la
 * lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-44 · Generar cargos del mes")
class US44GenerarCargosDelMesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final Locale SPANISH = Locale.forLanguageTag("es-AR");

    private static final String BLOCK = "us44_bloqueo_de_prueba";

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

    long activo;

    long cadete;

    long activoFee;

    long cadeteFee;

    long volley;

    long sub14;

    long general;

    long cadeteRate;

    long halfMonth;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        thisMonth = YearMonth.from(today);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 4400;

        for (int offset = -3; offset <= 1; offset++) {
            YearMonth ym = thisMonth.plusMonths(offset);
            jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)",
                    ym.getYear(), ym.getMonthValue(), Date.valueOf(ym.atDay(10)));
        }

        categoryAccount = createAccount("4.1.1.01.001", "Cuotas sociales");
        groupAccount = createAccount("4.1.2.04.001", "Vóley");

        activo = createCategory("Activo", 18, null, categoryAccount);
        cadete = createCategory("Cadete", 12, 17, categoryAccount);
        activoFee = membershipConcept(activo);
        cadeteFee = membershipConcept(cadete);
        price(activoFee, "15000", today.minusYears(1));
        price(cadeteFee, "9500", today.minusYears(1));

        volley = createDiscipline("Vóley");
        sub14 = createGroup(volley, "Sub-14", groupAccount, allMonths());
        general = activityConcept(sub14, null, null, true, true);
        cadeteRate = activityConcept(sub14, cadete, "Cadete", false, true);
        halfMonth = activityConcept(sub14, null, "Medio mes", false, true);
        price(general, "18000", today.minusYears(1));
        price(cadeteRate, "12000", today.minusYears(1));
        price(halfMonth, "9000", today.minusYears(1));
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE charges DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Qué se emite
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cuota societaria: a un socio activo se le emite un cargo de cuota societaria a su nombre")
    void cuotaSocietaria() {
        long member = adult("Juana", "Peralta");

        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);

        List<Map<String, Object>> rows = charges(member);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("charge_type", "MEMBERSHIP")
                .containsEntry("billing_period_id", (int) periodId(thisMonth));
        assertThat(rows.get(0).get("enrollment_id")).isNull();
    }

    @Test
    @DisplayName("Cargo por actividad: una inscripción activa a un grupo que cobra ese mes genera su cargo de actividad")
    void cargoPorActividad() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        Map<String, Object> row = activity(member, enrollment);
        assertThat(row).containsEntry("charge_type", "ACTIVITY");
        assertThat(((Number) row.get("billing_period_id")).longValue()).isEqualTo(periodId(thisMonth));
    }

    @Test
    @DisplayName("Cargos separados: un socio con dos inscripciones recibe tres cargos, no uno sumado")
    void cargosSeparados() {
        long sub16 = createGroup(volley, "Sub-16", groupAccount, allMonths());
        price(activityConcept(sub16, null, null, true, true), "20000", today.minusYears(1));
        long member = adult("Juana", "Peralta");
        long first = enroll(member, sub14, null);
        long second = enroll(member, sub16, null);

        generate(thisMonth);

        assertThat(charges(member)).hasSize(3);
        assertThat(amount(activity(member, first))).isEqualByComparingTo("18000");
        assertThat(amount(activity(member, second))).isEqualByComparingTo("20000");
        assertThat(amount(membership(member))).isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("Cargos ya emitidos: con un cargo no anulado del período no se emite otro, y el resto se genera igual")
    void cargosYaEmitidos() {
        long issued = adult("Juana", "Peralta");
        long enrollment = enroll(issued, sub14, null);
        insertCharge(issued, thisMonth, "MEMBERSHIP", null, activoFee, "PENDING");
        insertCharge(issued, thisMonth, "ACTIVITY", enrollment, general, "PENDING");
        long other = adult("Pedro", "Gómez");
        enroll(other, sub14, null);

        HttpResponse<String> response = generate(thisMonth);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(charges(issued)).hasSize(2).allSatisfy(row -> assertThat(row).containsEntry("description", "Cargo previo"));
        assertThat(charges(other)).hasSize(2);
        assertThat((Integer) JsonPath.read(response.body(), "$.issued")).isEqualTo(2);
    }

    @Test
    @DisplayName("Cargos anulados: con un cargo anulado del período no se vuelve a emitir")
    void cargosAnulados() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);
        insertCharge(member, thisMonth, "MEMBERSHIP", null, activoFee, "CANCELLED");
        insertCharge(member, thisMonth, "ACTIVITY", enrollment, general, "CANCELLED");

        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);

        assertThat(charges(member)).hasSize(2).allSatisfy(row -> assertThat(row).containsEntry("status", "CANCELLED"));
    }

    @Test
    @DisplayName("Socios dados de baja: a un socio inactivo no se le emite nada, aunque tenga inscripciones abiertas")
    void sociosDadosDeBaja() {
        long member = adult("Juana", "Peralta");
        enroll(member, sub14, null);
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = ? WHERE id = ?", Date.valueOf(today), member);
        long active = adult("Pedro", "Gómez");

        generate(thisMonth);

        assertThat(charges(member)).isEmpty();
        assertThat(charges(active)).hasSize(1);
    }

    @Test
    @DisplayName("Inscripciones cerradas: por una inscripción terminada no se emite cargo")
    void inscripcionesCerradas() {
        long member = adult("Juana", "Peralta");
        long closed = enroll(member, sub14, null);
        jdbc.update("UPDATE enrollments SET ended_on = ? WHERE id = ?", Date.valueOf(today.minusDays(1)), closed);

        generate(thisMonth);

        assertThat(charges(member)).extracting(row -> row.get("charge_type")).containsExactly("MEMBERSHIP");
    }

    @Test
    @DisplayName("Grupo que no se cobra ese mes: sus inscripciones activas no generan cargo")
    void grupoQueNoSeCobraEseMes() {
        List<Integer> otherMonths = new ArrayList<>(allMonths());
        otherMonths.remove(Integer.valueOf(thisMonth.getMonthValue()));
        long summer = createGroup(volley, "Verano", groupAccount, otherMonths);
        price(activityConcept(summer, null, null, true, true), "7000", today.minusYears(1));
        long member = adult("Juana", "Peralta");
        enroll(member, summer, null);
        long sub14Enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        assertThat(charges(member)).hasSize(2);
        assertThat(activity(member, sub14Enrollment)).isNotNull();
    }

    @Test
    @DisplayName("Precio cero: un concepto con precio vigente cero no emite cargos")
    void precioCero() {
        long lifetime = createCategory("Vitalicio", null, null, categoryAccount);
        price(membershipConcept(lifetime), "0", today.minusYears(1));
        long free = createGroup(volley, "Escuelita", groupAccount, allMonths());
        price(activityConcept(free, null, null, true, true), "0", today.minusYears(1));
        long member = member("Norma", "Giménez", LocalDate.of(1940, 5, 1), lifetime);
        enroll(member, free, null);
        long paying = enroll(member, sub14, null);

        HttpResponse<String> response = generate(thisMonth);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(charges(member)).hasSize(1);
        assertThat(activity(member, paying)).isNotNull();
    }

    // ------------------------------------------------------------------
    //  Qué concepto se usa
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Tarifa fija de la inscripción: el cargo sale de la tarifa elegida, aunque la categoría tenga otra")
    void tarifaFijaDeLaInscripcion() {
        long adult = adult("Juana", "Peralta");
        long adultEnrollment = enroll(adult, sub14, halfMonth);
        long cadet = cadet("Tomás", "Benítez");
        long cadetEnrollment = enroll(cadet, sub14, halfMonth);

        generate(thisMonth);

        assertThat(activity(adult, adultEnrollment)).containsEntry("concept_id", (int) halfMonth);
        assertThat(amount(activity(adult, adultEnrollment))).isEqualByComparingTo("9000");
        assertThat(activity(cadet, cadetEnrollment)).containsEntry("concept_id", (int) halfMonth);
        assertThat(amount(activity(cadet, cadetEnrollment))).isEqualByComparingTo("9000");
    }

    @Test
    @DisplayName("Tarifa fija desactivada: el cargo sale de la que le corresponde por su categoría")
    void tarifaFijaDesactivada() {
        long cadet = cadet("Tomás", "Benítez");
        long cadetEnrollment = enroll(cadet, sub14, halfMonth);
        long adult = adult("Juana", "Peralta");
        long adultEnrollment = enroll(adult, sub14, halfMonth);
        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", halfMonth);

        generate(thisMonth);

        assertThat(activity(cadet, cadetEnrollment)).containsEntry("concept_id", (int) cadeteRate);
        assertThat(activity(adult, adultEnrollment)).containsEntry("concept_id", (int) general);
    }

    @Test
    @DisplayName("Concepto por defecto: sin tarifa para su categoría, el cargo sale del concepto general del grupo")
    void conceptoPorDefecto() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        assertThat(activity(member, enrollment)).containsEntry("concept_id", (int) general);
        assertThat(amount(activity(member, enrollment))).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Tarifa por categoría: si su categoría tiene tarifa en el grupo, el cargo sale de esa tarifa")
    void tarifaPorCategoria() {
        long cadet = cadet("Tomás", "Benítez");
        long enrollment = enroll(cadet, sub14, null);

        generate(thisMonth);

        assertThat(activity(cadet, enrollment)).containsEntry("concept_id", (int) cadeteRate);
        assertThat(amount(activity(cadet, enrollment))).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Concepto de la cuota societaria: sale del concepto por defecto de la categoría del socio")
    void conceptoDeLaCuotaSocietaria() {
        long adult = adult("Juana", "Peralta");
        long cadet = cadet("Tomás", "Benítez");

        generate(thisMonth);

        assertThat(membership(adult)).containsEntry("concept_id", (int) activoFee);
        assertThat(amount(membership(adult))).isEqualByComparingTo("15000");
        assertThat(membership(cadet)).containsEntry("concept_id", (int) cadeteFee);
        assertThat(amount(membership(cadet))).isEqualByComparingTo("9500");
    }

    @Test
    @DisplayName("Conceptos inactivos: de una tarifa de categoría desactivada no sale ningún cargo; sale del general")
    void conceptosInactivos() {
        long cadet = cadet("Tomás", "Benítez");
        long enrollment = enroll(cadet, sub14, null);
        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", cadeteRate);

        generate(thisMonth);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges WHERE concept_id = ?", Integer.class, cadeteRate))
                .isZero();
        assertThat(activity(cadet, enrollment)).containsEntry("concept_id", (int) general);
    }

    @Test
    @DisplayName("De qué concepto salió: cada cargo emitido guarda su concepto")
    void deQueConceptoSalio() {
        long adult = adult("Juana", "Peralta");
        long adultEnrollment = enroll(adult, sub14, null);
        long cadet = cadet("Tomás", "Benítez");
        long cadetEnrollment = enroll(cadet, sub14, halfMonth);

        generate(thisMonth);

        assertThat(membership(adult)).containsEntry("concept_id", (int) activoFee);
        assertThat(activity(adult, adultEnrollment)).containsEntry("concept_id", (int) general);
        assertThat(membership(cadet)).containsEntry("concept_id", (int) cadeteFee);
        assertThat(activity(cadet, cadetEnrollment)).containsEntry("concept_id", (int) halfMonth);
    }

    // ------------------------------------------------------------------
    //  Con qué datos se emite
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Importe del precio vigente: sale el último vigente hoy, aunque se haya cargado este mismo día")
    void importeDelPrecioVigente() {
        price(general, "19500", today);
        price(activoFee, "16000", today.minusDays(40));
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        assertThat(amount(activity(member, enrollment))).isEqualByComparingTo("19500");
        assertThat(amount(membership(member))).isEqualByComparingTo("16000");
    }

    @Test
    @DisplayName("Descripción: el nombre completo del concepto más el período")
    void descripcion() {
        long adult = adult("Juana", "Peralta");
        long adultEnrollment = enroll(adult, sub14, null);
        long cadet = cadet("Tomás", "Benítez");
        long cadetEnrollment = enroll(cadet, sub14, null);
        long half = adult("Rosa", "Luna");
        long halfEnrollment = enroll(half, sub14, halfMonth);
        String period = monthName(thisMonth);

        generate(thisMonth);

        assertThat(membership(adult)).containsEntry("description", "Cuota societaria - Activo - " + period);
        assertThat(membership(cadet)).containsEntry("description", "Cuota societaria - Cadete - " + period);
        assertThat(activity(adult, adultEnrollment)).containsEntry("description", "Vóley - Sub-14 - " + period);
        assertThat(activity(cadet, cadetEnrollment)).containsEntry("description", "Vóley - Sub-14 - Cadete - " + period);
        assertThat(activity(half, halfEnrollment)).containsEntry("description", "Vóley - Sub-14 - Medio mes - " + period);
    }

    @Test
    @DisplayName("Cuenta de ingresos: la cuota con la cuenta de la categoría, la actividad con la del grupo")
    void cuentaDeIngresos() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        assertThat(membership(member)).containsEntry("income_account_id", (int) categoryAccount);
        assertThat(activity(member, enrollment)).containsEntry("income_account_id", (int) groupAccount);
    }

    @Test
    @DisplayName("Socio mayor de edad: sus cargos se le reclaman a él mismo")
    void socioMayorDeEdad() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);

        generate(thisMonth);

        long person = personOf(member);
        assertThat(((Number) membership(member).get("billed_to_person_id")).longValue()).isEqualTo(person);
        assertThat(((Number) activity(member, enrollment).get("billed_to_person_id")).longValue()).isEqualTo(person);
    }

    @Test
    @DisplayName("Socio menor de edad: sus cargos se le reclaman a su responsable primario, no al secundario")
    void socioMenorDeEdad() {
        long cadet = cadet("Tomás", "Benítez");
        long enrollment = enroll(cadet, sub14, null);
        long secondary = createPerson("Laura", "Benítez");
        guardian(cadet, secondary, false);

        generate(thisMonth);

        long primary = jdbc.queryForObject("SELECT guardian_person_id FROM member_guardians WHERE member_id = ? "
                + "AND is_primary", Long.class, cadet);
        assertThat(((Number) membership(cadet).get("billed_to_person_id")).longValue()).isEqualTo(primary);
        assertThat(((Number) activity(cadet, enrollment).get("billed_to_person_id")).longValue()).isEqualTo(primary);
        assertThat(((Number) membership(cadet).get("member_id")).longValue()).as("quién lo generó").isEqualTo(cadet);
    }

    @Test
    @DisplayName("Estado inicial: cada cargo queda pendiente, sin pago y con el vencimiento del período")
    void estadoInicial() {
        long member = adult("Juana", "Peralta");
        enroll(member, sub14, null);

        generate(thisMonth);

        assertThat(charges(member)).hasSize(2).allSatisfy(row -> {
            assertThat(row).containsEntry("status", "PENDING");
            assertThat(row.get("payment_id")).isNull();
            // El vencimiento efectivo: el propio del cargo o, si no tiene, el del período (como lo leen los listados).
            assertThat(jdbc.queryForList("SELECT COALESCE(c.due_date, bp.due_date) FROM charges c JOIN billing_periods bp "
                    + "ON bp.id = c.billing_period_id WHERE c.member_id = ?", Date.class, member))
                    .containsOnly(Date.valueOf(thisMonth.atDay(10)));
        });
    }

    // ------------------------------------------------------------------
    //  Atomicidad
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Falta un dato para facturar: sin precio, sin cuenta o menor sin responsable rechaza todo y no emite nada")
    void faltaUnDatoParaFacturar() {
        long complete = adult("Pedro", "Gómez");
        enroll(complete, sub14, null);

        // Sin precio vigente hoy: el único precio empieza mañana.
        long noPrice = createGroup(volley, "Sub-16", groupAccount, allMonths());
        long noPriceConcept = activityConcept(noPrice, null, null, true, true);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 5000, ?)", noPriceConcept,
                Date.valueOf(today.plusDays(1)));
        long a = adult("Juana", "Peralta");
        enroll(a, noPrice, null);
        assertRejected("missingPrice");

        // Sin cuenta de ingresos: el grupo no tiene cuenta.
        jdbc.update("DELETE FROM enrollments WHERE member_id = ?", a);
        long noAccount = createGroup(volley, "Sub-18", null, allMonths());
        price(activityConcept(noAccount, null, null, true, true), "5000", today.minusYears(1));
        enroll(a, noAccount, null);
        assertRejected("missingAccount");

        // Menor sin responsable primario.
        jdbc.update("DELETE FROM enrollments WHERE member_id = ?", a);
        long orphan = member("Lucas", "Sosa", today.minusYears(14), cadete);
        assertRejected("minorsWithoutGuardian");
        guardian(orphan, createPerson("Marta", "Sosa"), true);

        HttpResponse<String> response = generate(thisMonth);
        assertThat(response.statusCode()).as("con todo completo, genera").isEqualTo(200);
    }

    @Test
    @DisplayName("Socios pendientes de reclasificar: un socio fuera del rango de edad de su categoría rechaza la generación")
    void sociosPendientesDeReclasificar() {
        adult("Pedro", "Gómez");
        long outOfRange = member("Lucía", "Acosta", today.minusYears(30), cadete);
        long fixed = member("Ana", "Ríos", today.minusYears(40), cadete);
        jdbc.update("UPDATE members SET category_overridden = true WHERE id = ?", fixed);

        HttpResponse<String> response = generate(thisMonth);

        Errors.verify(response, 409, "MISSING_BILLING_DATA");
        assertThat(JsonPath.<List<Integer>>read(response.body(), "$.details.pendingReclassification[*].memberId"))
                .containsExactly((int) outOfRange);
        assertThat(count()).isZero();

        jdbc.update("UPDATE members SET member_category_id = ? WHERE id = ?", activo, outOfRange);
        assertThat(generate(thisMonth).statusCode()).as("la fijada a mano no bloquea").isEqualTo(200);
    }

    @Test
    @DisplayName("Se informa qué falta: las cuatro listas con los conceptos y socios que provocaron el rechazo")
    void seInformaQueFalta() {
        long noPriceGroup = createGroup(volley, "Sub-16", groupAccount, allMonths());
        long noPrice = activityConcept(noPriceGroup, null, null, true, true);
        long a = adult("Juana", "Peralta");
        long b = adult("Pedro", "Gómez");
        enroll(a, noPriceGroup, null);
        enroll(b, noPriceGroup, null);
        long noAccountCategory = createCategory("Adherente", null, null, null);
        long noAccountFee = membershipConcept(noAccountCategory);
        price(noAccountFee, "4000", today.minusYears(1));
        member("Raúl", "Díaz", LocalDate.of(1970, 1, 1), noAccountCategory);
        long orphan = member("Lucas", "Sosa", today.minusYears(14), cadete);
        long outOfRange = member("Lucía", "Acosta", today.minusYears(30), cadete);

        HttpResponse<String> response = generate(thisMonth);

        Errors.verify(response, 409, "MISSING_BILLING_DATA");
        String body = response.body();
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.missingPrice[*].conceptId")).containsExactly((int) noPrice);
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.missingPrice[*].affected")).containsExactly(2);
        assertThat((String) JsonPath.read(body, "$.details.missingPrice[0].conceptName")).contains("Sub-16");
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.missingAccount[*].conceptId"))
                .containsExactly((int) noAccountFee);
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.missingAccount[*].affected")).containsExactly(1);
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.minorsWithoutGuardian[*].memberId"))
                .containsExactly((int) orphan);
        assertThat((String) JsonPath.read(body, "$.details.minorsWithoutGuardian[0].name")).contains("Sosa");
        assertThat(JsonPath.<List<Integer>>read(body, "$.details.pendingReclassification[*].memberId"))
                .containsExactly((int) outOfRange);
        assertThat(JsonPath.<Integer>read(body, "$.details.pendingReclassification[0].age")).isEqualTo(30);
        assertThat((String) JsonPath.read(body, "$.details.pendingReclassification[0].category")).isEqualTo("Cadete");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Falla en el medio: si la emisión falla, no queda ningún cargo y el período sigue sin generar")
    void fallaEnElMedio() {
        adult("Juana", "Peralta");
        long blocked = adult("Pedro", "Gómez");
        enroll(blocked, sub14, null);
        adult("Rosa", "Luna");
        jdbc.execute("ALTER TABLE charges ADD CONSTRAINT " + BLOCK + " CHECK (member_id <> " + blocked + ") NOT VALID");

        HttpResponse<String> response = generate(thisMonth);

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(count()).isZero();
        assertThat(jdbc.queryForMap("SELECT status::text AS status, generated_at FROM billing_periods WHERE id = ?",
                periodId(thisMonth))).containsEntry("status", "OPEN").containsEntry("generated_at", null);
    }

    // ------------------------------------------------------------------
    //  Qué período se puede generar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Mes en curso o siguiente: los dos se pueden generar")
    void mesEnCursoOSiguiente() {
        long member = adult("Juana", "Peralta");

        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);
        assertThat(generate(thisMonth.plusMonths(1)).statusCode()).isEqualTo(200);

        assertThat(charges(member)).extracting(row -> ((Number) row.get("billing_period_id")).longValue())
                .containsExactlyInAnyOrder(periodId(thisMonth), periodId(thisMonth.plusMonths(1)));
    }

    @Test
    @DisplayName("Período pasado: un mes anterior responde PERIOD_OUT_OF_RANGE, igual que uno más allá del siguiente")
    void periodoPasado() {
        adult("Juana", "Peralta");
        YearMonth far = thisMonth.plusMonths(2);
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)", far.getYear(),
                far.getMonthValue(), Date.valueOf(far.atDay(10)));

        Errors.verify(generate(thisMonth.minusMonths(1)), 409, "PERIOD_OUT_OF_RANGE");
        Errors.verify(generate(far), 409, "PERIOD_OUT_OF_RANGE");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("El período queda marcado: queda generado con la fecha y hora, y el listado de períodos lo muestra")
    void elPeriodoQuedaMarcado() {
        adult("Juana", "Peralta");
        Instant before = Instant.now().minusSeconds(5);

        HttpResponse<String> response = generate(thisMonth);

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> period = jdbc.queryForMap("SELECT status::text AS status, generated_at FROM billing_periods "
                + "WHERE id = ?", periodId(thisMonth));
        assertThat(period).containsEntry("status", "GENERATED");
        Instant generatedAt = ((Timestamp) period.get("generated_at")).toInstant();
        assertThat(Duration.between(before, generatedAt).toSeconds()).isBetween(0L, 120L);
        assertThat((String) JsonPath.read(response.body(), "$.period.status")).isEqualTo("GENERATED");
        assertThat((Object) JsonPath.read(response.body(), "$.period.generatedAt")).isNotNull();

        YearMonth next = thisMonth.plusMonths(1);
        String list = staff.get("/api/billing-periods?year=" + thisMonth.getYear()).body();
        String nextList = staff.get("/api/billing-periods?year=" + next.getYear()).body();
        assertThat(JsonPath.<List<Object>>read(list, "$[?(@.id == " + periodId(thisMonth) + ")].generatedAt"))
                .hasSize(1).doesNotContainNull();
        assertThat(JsonPath.<List<Object>>read(nextList, "$[?(@.id == " + periodId(next) + ")].generatedAt"))
                .hasSize(1).containsOnlyNulls();
    }

    @Test
    @DisplayName("Período ya generado: generarlo de nuevo responde PERIOD_ALREADY_GENERATED y no emite nada")
    void periodoYaGenerado() {
        adult("Juana", "Peralta");
        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);
        long late = adult("Pedro", "Gómez");

        HttpResponse<String> response = generate(thisMonth);

        Errors.verify(response, 409, "PERIOD_ALREADY_GENERATED");
        assertThat((Object) JsonPath.read(response.body(), "$.details.generatedAt")).isNotNull();
        assertThat(charges(late)).isEmpty();
    }

    @Test
    @DisplayName("Período sin crear: si el mes siguiente no tiene período, responde PERIOD_NOT_FOUND")
    void periodoSinCrear() {
        adult("Juana", "Peralta");
        YearMonth next = thisMonth.plusMonths(1);
        jdbc.update("DELETE FROM billing_periods WHERE year = ? AND month = ?", next.getYear(), next.getMonthValue());

        Errors.verify(generate(next), 404, "PERIOD_NOT_FOUND");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Resultado: informa cuántos cargos se emitieron y por qué total, sin contar precio cero ni ya emitidos")
    void resultado() {
        long adult = adult("Juana", "Peralta");
        enroll(adult, sub14, null);
        long cadet = cadet("Tomás", "Benítez");
        enroll(cadet, sub14, halfMonth);
        long lifetime = createCategory("Vitalicio", null, null, categoryAccount);
        price(membershipConcept(lifetime), "0", today.minusYears(1));
        member("Norma", "Giménez", LocalDate.of(1940, 5, 1), lifetime);
        long issued = adult("Pedro", "Gómez");
        insertCharge(issued, thisMonth, "MEMBERSHIP", null, activoFee, "PENDING");

        HttpResponse<String> response = generate(thisMonth);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        // Juana: 15.000 + 18.000; Tomás: 9.500 + 9.000.
        assertThat((Integer) JsonPath.read(response.body(), "$.issued")).isEqualTo(4);
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.totalAmount").toString()))
                .isEqualByComparingTo("51500");
        assertThat(((Number) JsonPath.read(response.body(), "$.period.id")).longValue()).isEqualTo(periodId(thisMonth));
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría y administrador: los dos generan; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        adult("Juana", "Peralta");
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(loggedIn(email).post(url(thisMonth), "{}"), 403, "FORBIDDEN");
        }
        assertThat(count()).isZero();

        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        assertThat(loggedIn("admin@gmail.com").post(url(thisMonth.plusMonths(1)), "{}").statusCode()).isEqualTo(200);
        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Dos generaciones a la vez: solo una emite cargos y la otra responde PERIOD_ALREADY_GENERATED")
    void dosGeneracionesALaVez() throws Exception {
        for (int i = 0; i < 40; i++) {
            enroll(adult("Socio", "Número " + i), sub14, null);
        }
        Client other = loggedIn("secretaria@gmail.com");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<HttpResponse<String>>> calls = List.of(() -> staff.post(url(thisMonth), "{}"),
                    () -> other.post(url(thisMonth), "{}"));
            List<Future<HttpResponse<String>>> results = pool.invokeAll(calls);
            List<Integer> statuses = new ArrayList<>();
            for (Future<HttpResponse<String>> result : results) {
                HttpResponse<String> response = result.get();
                statuses.add(response.statusCode());
                if (response.statusCode() != 200) {
                    Errors.verify(response, 409, "PERIOD_ALREADY_GENERATED");
                }
            }
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count()).isEqualTo(80);
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).post(url(thisMonth), "{}"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(YearMonth month) {
        return "/api/billing-periods/" + month.getYear() + "/" + month.getMonthValue() + "/generate";
    }

    private HttpResponse<String> generate(YearMonth month) {
        return staff.post(url(month), "{}");
    }

    private void assertRejected(String list) {
        HttpResponse<String> response = generate(thisMonth);
        Errors.verify(response, 409, "MISSING_BILLING_DATA");
        assertThat(JsonPath.<List<Object>>read(response.body(), "$.details." + list)).as(list).isNotEmpty();
        assertThat(count()).as("no se emite nada, ni lo completo").isZero();
        assertThat(jdbc.queryForObject("SELECT status::text FROM billing_periods WHERE id = ?", String.class,
                periodId(thisMonth))).isEqualTo("OPEN");
    }

    private static String monthName(YearMonth month) {
        String name = month.getMonth().getDisplayName(TextStyle.FULL_STANDALONE, SPANISH);
        return Character.toUpperCase(name.charAt(0)) + name.substring(1) + " " + month.getYear();
    }

    private static List<Integer> allMonths() {
        return IntStream.rangeClosed(1, 12).boxed().toList();
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class);
    }

    private long periodId(YearMonth month) {
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    private List<Map<String, Object>> charges(long memberId) {
        return jdbc.queryForList("SELECT id, billing_period_id, member_id, billed_to_person_id, charge_type::text AS "
                + "charge_type, enrollment_id, concept_id, description, amount, income_account_id, due_date, "
                + "status::text AS status, payment_id FROM charges WHERE member_id = ? ORDER BY id", memberId);
    }

    private Map<String, Object> membership(long memberId) {
        List<Map<String, Object>> rows = charges(memberId).stream()
                .filter(row -> "MEMBERSHIP".equals(row.get("charge_type"))).toList();
        assertThat(rows).as("cuota societaria del socio %d", memberId).hasSize(1);
        return rows.get(0);
    }

    private Map<String, Object> activity(long memberId, long enrollmentId) {
        List<Map<String, Object>> rows = charges(memberId).stream()
                .filter(row -> row.get("enrollment_id") != null
                        && ((Number) row.get("enrollment_id")).longValue() == enrollmentId).toList();
        assertThat(rows).as("cargo de la inscripción %d", enrollmentId).hasSize(1);
        return rows.get(0);
    }

    private static BigDecimal amount(Map<String, Object> row) {
        return (BigDecimal) row.get("amount");
    }

    /** Un cargo que ya existía antes de generar, pendiente o anulado. */
    private void insertCharge(long memberId, YearMonth month, String type, Long enrollmentId, long conceptId,
                              String status) {
        boolean cancelled = "CANCELLED".equals(status);
        jdbc.update("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, enrollment_id, "
                        + "concept_id, description, amount, income_account_id, status, cancelled_on, cancelled_reason) "
                        + "VALUES (?, ?, ?, ?::charge_type, ?, ?, 'Cargo previo', 1000, ?, ?::charge_status, ?, ?)",
                periodId(month), memberId, personOf(memberId), type, enrollmentId, conceptId, categoryAccount,
                status, cancelled ? Date.valueOf(today) : null, cancelled ? "Prueba" : null);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private long createAccount(String numberCode, String name) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, 'INCOME', true, true) RETURNING id", Long.class, numberCode, name);
    }

    private long createCategory(String name, Integer minAge, Integer maxAge, Long accountId) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, min_age, max_age, is_active, income_account_id) "
                + "VALUES (?, ?, ?, true, ?) RETURNING id", Long.class, name, minAge, maxAge, accountId);
    }

    private long membershipConcept(long categoryId) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, categoryId);
    }

    private long createDiscipline(String name) {
        return jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES (?, 'tabler:ball-volleyball', '#1D4ED8', true) RETURNING id", Long.class, name);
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
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, member_category_id, "
                + "name, is_default, is_active) VALUES ('ACTIVITY', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, groupId, categoryId, name, isDefault, active);
    }

    private void price(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                conceptId, new BigDecimal(amount), Date.valueOf(validFrom));
    }

    private long createPerson(String firstName, String lastName) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1980-01-01') RETURNING id", Long.class, firstName, lastName);
    }

    private long member(String firstName, String lastName, LocalDate birthDate, long categoryId) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, firstName, lastName, Date.valueOf(birthDate));
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, nextMemberNumber++,
                categoryId);
    }

    /** Un socio Activo de 46 años. */
    private long adult(String firstName, String lastName) {
        return member(firstName, lastName, LocalDate.of(1980, 1, 1), activo);
    }

    /** Un socio Cadete de 15 años, con su madre como responsable primaria. */
    private long cadet(String firstName, String lastName) {
        long member = member(firstName, lastName, today.minusYears(15), cadete);
        guardian(member, createPerson("María", lastName), true);
        return member;
    }

    private void guardian(long memberId, long personId, boolean primary) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                + "VALUES (?, ?, 'Madre', ?)", memberId, personId, primary);
    }

    private long enroll(long memberId, long groupId, Long conceptId) {
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, concept_id) "
                + "VALUES (?, ?, ?, ?) RETURNING id", Long.class, memberId, groupId,
                Date.valueOf(today.minusMonths(2)), conceptId);
    }
}
