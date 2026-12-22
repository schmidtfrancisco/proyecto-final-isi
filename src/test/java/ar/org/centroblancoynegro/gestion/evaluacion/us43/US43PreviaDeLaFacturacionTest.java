package ar.org.centroblancoynegro.gestion.evaluacion.us43;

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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-43 · Revisar la previa de la facturación del mes.
 *
 * Son de caja negra: socios, categorías, grupos, conceptos, precios e
 * inscripciones se cargan con SQL directo; la previa (y, para compararla, la
 * generación) se piden por HTTP. Casi todos revisan el mes en curso del club
 * (America/Argentina/Buenos_Aires). Los períodos existen desde tres meses
 * antes hasta el mes siguiente, con vencimiento el día 10.
 *
 * Datos base:
 *   Categorías: Activo (18 años o más, cuota $15.000) y Cadete (12 a 17, cuota $9.500).
 *   Vóley · Sub-14, que cobra todos los meses: general $18.000, tarifa Cadete $12.000
 *   y «Medio mes» $9.000.
 *
 * Los links de cada faltante a su pantalla, el selector de período y la
 * confirmación en pantalla van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-43 · Revisar la previa de la facturación del mes")
class US43PreviaDeLaFacturacionTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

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

    // ------------------------------------------------------------------
    //  Lo que se va a emitir
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Resumen del período: cuántas cuotas societarias y cuántos cargos de actividad, y el total de cada grupo")
    void resumenDelPeriodo() {
        enroll(adult("Juana", "Peralta"), sub14, null);
        enroll(cadet("Tomás", "Benítez"), sub14, null);

        String body = preview(thisMonth);

        assertThat((Integer) JsonPath.read(body, "$.membership.count")).isEqualTo(2);
        assertThat(amount(body, "$.membership.total")).isEqualByComparingTo("24500");
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isEqualTo(2);
        assertThat(amount(body, "$.activity.total")).isEqualByComparingTo("30000");
        assertThat((Integer) JsonPath.read(body, "$.period.month")).isEqualTo(thisMonth.getMonthValue());
    }

    @Test
    @DisplayName("Detalle por concepto: cantidad, importe unitario y total; primero las cuotas y después las actividades, en orden alfabético")
    void detallePorConcepto() {
        long basket = createDiscipline("Básquet");
        long mini = createGroup(basket, "Mini", groupAccount, allMonths());
        long miniGeneral = activityConcept(mini, null, null, true, true);
        price(miniGeneral, "11000", today.minusYears(1));
        long a = adult("Juana", "Peralta");
        long b = adult("Pedro", "Gómez");
        enroll(a, sub14, null);
        enroll(b, sub14, null);
        enroll(cadet("Tomás", "Benítez"), sub14, null);
        enroll(a, mini, null);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Integer>>read(body, "$.concepts[*].conceptId")).containsExactly((int) activoFee,
                (int) cadeteFee, (int) miniGeneral, (int) general, (int) cadeteRate);
        assertThat(JsonPath.<List<String>>read(body, "$.concepts[*].chargeType")).containsExactly("MEMBERSHIP",
                "MEMBERSHIP", "ACTIVITY", "ACTIVITY", "ACTIVITY");
        assertThat(JsonPath.<List<Integer>>read(body, "$.concepts[*].count")).containsExactly(2, 1, 1, 2, 1);
        assertThat(amounts(body, "$.concepts[*].unitAmount")).containsExactly(new BigDecimal("15000"),
                new BigDecimal("9500"), new BigDecimal("11000"), new BigDecimal("18000"), new BigDecimal("12000"));
        assertThat(amounts(body, "$.concepts[*].total")).containsExactly(new BigDecimal("30000"),
                new BigDecimal("9500"), new BigDecimal("11000"), new BigDecimal("36000"), new BigDecimal("12000"));
        assertThat((String) JsonPath.read(body, "$.concepts[2].conceptName")).contains("Básquet").contains("Mini");
    }

    @Test
    @DisplayName("Tarifa por categoría: un cadete figura bajo la tarifa de su categoría y no bajo el general")
    void tarifaPorCategoria() {
        enroll(cadet("Tomás", "Benítez"), sub14, null);

        String body = preview(thisMonth);

        assertThat(countOf(body, cadeteRate)).isEqualTo(1);
        assertThat(countOf(body, general)).isZero();
    }

    @Test
    @DisplayName("Tarifa fija de la inscripción: figura bajo la tarifa elegida; si está desactivada, bajo la de su categoría")
    void tarifaFijaDeLaInscripcion() {
        enroll(adult("Juana", "Peralta"), sub14, halfMonth);
        enroll(cadet("Tomás", "Benítez"), sub14, halfMonth);

        String fixed = preview(thisMonth);
        assertThat(countOf(fixed, halfMonth)).isEqualTo(2);
        assertThat(countOf(fixed, general)).isZero();
        assertThat(countOf(fixed, cadeteRate)).isZero();

        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", halfMonth);
        String inactive = preview(thisMonth);
        assertThat(countOf(inactive, halfMonth)).isZero();
        assertThat(countOf(inactive, general)).isEqualTo(1);
        assertThat(countOf(inactive, cadeteRate)).isEqualTo(1);
    }

    @Test
    @DisplayName("El precio es el vigente hoy: muestra el último precio, aunque se haya cargado hoy")
    void elPrecioEsElVigenteHoy() {
        price(general, "19500", today);
        enroll(adult("Juana", "Peralta"), sub14, null);

        String body = preview(thisMonth);

        assertThat(amount(body, "$.concepts[?(@.conceptId == " + general + ")].unitAmount")).isEqualByComparingTo("19500");
    }

    @Test
    @DisplayName("Socios inactivos excluidos: un socio dado de baja no figura, ni por su cuota ni por sus inscripciones")
    void sociosInactivosExcluidos() {
        long gone = adult("Juana", "Peralta");
        enroll(gone, sub14, null);
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = ? WHERE id = ?", Date.valueOf(today), gone);
        adult("Pedro", "Gómez");

        String body = preview(thisMonth);

        assertThat((Integer) JsonPath.read(body, "$.membership.count")).isEqualTo(1);
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isZero();
    }

    @Test
    @DisplayName("Grupos que no se cobran ese mes: sus inscripciones activas no figuran")
    void gruposQueNoSeCobranEseMes() {
        List<Integer> otherMonths = new ArrayList<>(allMonths());
        otherMonths.remove(Integer.valueOf(thisMonth.getMonthValue()));
        long summer = createGroup(volley, "Verano", groupAccount, otherMonths);
        long summerGeneral = activityConcept(summer, null, null, true, true);
        price(summerGeneral, "7000", today.minusYears(1));
        long member = adult("Juana", "Peralta");
        enroll(member, summer, null);
        enroll(member, sub14, null);

        String body = preview(thisMonth);

        assertThat(countOf(body, summerGeneral)).isZero();
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isEqualTo(1);
    }

    @Test
    @DisplayName("Conceptos con precio cero: no se cuentan entre los cargos a emitir y se informa aparte cuántos quedan sin cargo")
    void conceptosConPrecioCero() {
        long lifetime = createCategory("Vitalicio", null, null, categoryAccount);
        long lifetimeFee = membershipConcept(lifetime);
        price(lifetimeFee, "0", today.minusYears(1));
        long free = createGroup(volley, "Escuelita", groupAccount, allMonths());
        long freeGeneral = activityConcept(free, null, null, true, true);
        price(freeGeneral, "0", today.minusYears(1));
        long member = member("Norma", "Giménez", LocalDate.of(1940, 5, 1), lifetime);
        enroll(member, free, null);
        enroll(member, sub14, null);

        String body = preview(thisMonth);

        assertThat((Integer) JsonPath.read(body, "$.zeroPriceCount")).isEqualTo(2);
        assertThat(countOf(body, lifetimeFee)).isZero();
        assertThat(countOf(body, freeGeneral)).isZero();
        assertThat((Integer) JsonPath.read(body, "$.membership.count")).isZero();
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Lo que ya está emitido
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cargos ya emitidos: se informa cuántos hay y no se cuentan entre los que se van a emitir")
    void cargosYaEmitidos() {
        long issued = adult("Juana", "Peralta");
        long enrollment = enroll(issued, sub14, null);
        insertCharge(issued, thisMonth, "MEMBERSHIP", null, activoFee, "PENDING");
        insertCharge(issued, thisMonth, "ACTIVITY", enrollment, general, "PENDING");
        enroll(adult("Pedro", "Gómez"), sub14, null);

        String body = preview(thisMonth);

        assertThat((Integer) JsonPath.read(body, "$.alreadyIssuedCount")).isEqualTo(2);
        assertThat((Integer) JsonPath.read(body, "$.membership.count")).isEqualTo(1);
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isEqualTo(1);
    }

    @Test
    @DisplayName("Cargos anulados: un socio o una inscripción con cargo anulado no se cuenta, ni como ya emitido")
    void cargosAnulados() {
        long member = adult("Juana", "Peralta");
        long enrollment = enroll(member, sub14, null);
        insertCharge(member, thisMonth, "MEMBERSHIP", null, activoFee, "CANCELLED");
        insertCharge(member, thisMonth, "ACTIVITY", enrollment, general, "CANCELLED");

        String body = preview(thisMonth);

        assertThat((Integer) JsonPath.read(body, "$.membership.count")).isZero();
        assertThat((Integer) JsonPath.read(body, "$.activity.count")).isZero();
        assertThat((Integer) JsonPath.read(body, "$.alreadyIssuedCount")).isZero();
    }

    @Test
    @DisplayName("Período ya generado: muestra lo que quedaría por emitir y no se puede generar")
    void periodoYaGenerado() {
        enroll(adult("Juana", "Peralta"), sub14, null);
        assertThat(generate(thisMonth).statusCode()).isEqualTo(200);

        String nothingLeft = preview(thisMonth);
        assertThat((String) JsonPath.read(nothingLeft, "$.period.status")).isEqualTo("GENERATED");
        assertThat((Object) JsonPath.read(nothingLeft, "$.period.generatedAt")).isNotNull();
        assertThat((Integer) JsonPath.read(nothingLeft, "$.membership.count")).isZero();
        assertThat((Integer) JsonPath.read(nothingLeft, "$.alreadyIssuedCount")).isEqualTo(2);
        assertThat((Boolean) JsonPath.read(nothingLeft, "$.readyToGenerate")).isFalse();

        adult("Pedro", "Gómez");
        String delta = preview(thisMonth);
        assertThat((Integer) JsonPath.read(delta, "$.membership.count")).isEqualTo(1);
        assertThat((Boolean) JsonPath.read(delta, "$.readyToGenerate")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Lo que bloquea
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socios pendientes de reclasificar: aparecen con su categoría y su edad, y no se puede generar")
    void sociosPendientesDeReclasificar() {
        adult("Pedro", "Gómez");
        long outOfRange = member("Lucía", "Acosta", today.minusYears(30), cadete);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Integer>>read(body, "$.pendingReclassification[*].memberId"))
                .containsExactly((int) outOfRange);
        assertThat((String) JsonPath.read(body, "$.pendingReclassification[0].category")).isEqualTo("Cadete");
        assertThat((Integer) JsonPath.read(body, "$.pendingReclassification[0].age")).isEqualTo(30);
        assertThat((String) JsonPath.read(body, "$.pendingReclassification[0].name")).contains("Acosta");
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isFalse();
    }

    @Test
    @DisplayName("Categoría fijada a mano excluida: con la categoría fijada a mano no aparece como pendiente")
    void categoriaFijadaAManoExcluida() {
        long fixed = member("Ana", "Ríos", today.minusYears(40), cadete);
        jdbc.update("UPDATE members SET category_overridden = true WHERE id = ?", fixed);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Object>>read(body, "$.pendingReclassification")).isEmpty();
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isTrue();
    }

    @Test
    @DisplayName("Concepto sin precio vigente: aparece con la cantidad de cargos que no se podrían emitir")
    void conceptoSinPrecioVigente() {
        long sub16 = createGroup(volley, "Sub-16", groupAccount, allMonths());
        long noPrice = activityConcept(sub16, null, null, true, true);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 5000, ?)", noPrice,
                Date.valueOf(today.plusDays(1)));
        enroll(adult("Juana", "Peralta"), sub16, null);
        enroll(adult("Pedro", "Gómez"), sub16, null);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Integer>>read(body, "$.missingPrice[*].conceptId")).containsExactly((int) noPrice);
        assertThat(JsonPath.<List<Integer>>read(body, "$.missingPrice[*].affected")).containsExactly(2);
        assertThat((String) JsonPath.read(body, "$.missingPrice[0].conceptName")).contains("Sub-16");
        assertThat(countOf(body, noPrice)).isZero();
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isFalse();
    }

    @Test
    @DisplayName("Concepto sin cuenta: una categoría o un grupo sin cuenta de ingresos aparece con sus cargos afectados")
    void conceptoSinCuenta() {
        long noAccountCategory = createCategory("Adherente", null, null, null);
        long noAccountFee = membershipConcept(noAccountCategory);
        price(noAccountFee, "4000", today.minusYears(1));
        member("Raúl", "Díaz", LocalDate.of(1970, 1, 1), noAccountCategory);
        long noAccountGroup = createGroup(volley, "Sub-18", null, allMonths());
        long groupGeneral = activityConcept(noAccountGroup, null, null, true, true);
        price(groupGeneral, "5000", today.minusYears(1));
        enroll(adult("Juana", "Peralta"), noAccountGroup, null);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Integer>>read(body, "$.missingAccount[*].conceptId"))
                .containsExactlyInAnyOrder((int) noAccountFee, (int) groupGeneral);
        assertThat(JsonPath.<List<Integer>>read(body, "$.missingAccount[*].affected")).containsOnly(1);
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isFalse();
    }

    @Test
    @DisplayName("Menor sin responsable primario: aparece señalado; con solo un responsable secundario también")
    void menorSinResponsablePrimario() {
        long orphan = member("Lucas", "Sosa", today.minusYears(14), cadete);
        long secondaryOnly = member("Mía", "Luna", today.minusYears(13), cadete);
        guardian(secondaryOnly, createPerson("Rosa", "Luna"), false);
        cadet("Tomás", "Benítez");

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Integer>>read(body, "$.minorsWithoutGuardian[*].memberId"))
                .containsExactlyInAnyOrder((int) orphan, (int) secondaryOnly);
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isFalse();
    }

    @Test
    @DisplayName("Concepto con precio cero no es faltante: no aparece como faltante y el período queda listo")
    void conceptoConPrecioCeroNoEsFaltante() {
        long lifetime = createCategory("Vitalicio", null, null, categoryAccount);
        price(membershipConcept(lifetime), "0", today.minusYears(1));
        member("Norma", "Giménez", LocalDate.of(1940, 5, 1), lifetime);

        String body = preview(thisMonth);

        assertThat(JsonPath.<List<Object>>read(body, "$.missingPrice")).isEmpty();
        assertThat(JsonPath.<List<Object>>read(body, "$.missingAccount")).isEmpty();
        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isTrue();
    }

    @Test
    @DisplayName("Todo listo: sin faltantes y sin generar, readyToGenerate es true y las cuatro listas vienen vacías")
    void todoListo() {
        enroll(adult("Juana", "Peralta"), sub14, null);
        enroll(cadet("Tomás", "Benítez"), sub14, halfMonth);

        String body = preview(thisMonth);

        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isTrue();
        for (String list : List.of("missingPrice", "missingAccount", "minorsWithoutGuardian", "pendingReclassification")) {
            assertThat(JsonPath.<List<Object>>read(body, "$." + list)).as(list).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    //  Qué período se puede revisar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Mes en curso o siguiente: los dos tienen previa")
    void mesEnCursoOSiguiente() {
        adult("Juana", "Peralta");
        YearMonth next = thisMonth.plusMonths(1);

        HttpResponse<String> current = staff.get(previewUrl(thisMonth));
        HttpResponse<String> following = staff.get(previewUrl(next));

        assertThat(current.statusCode()).isEqualTo(200);
        assertThat(following.statusCode()).isEqualTo(200);
        assertThat((Integer) JsonPath.read(following.body(), "$.period.year")).isEqualTo(next.getYear());
        assertThat((Integer) JsonPath.read(following.body(), "$.period.month")).isEqualTo(next.getMonthValue());
        assertThat((Integer) JsonPath.read(following.body(), "$.membership.count")).isEqualTo(1);
    }

    @Test
    @DisplayName("Período fuera de rango: un mes anterior o más allá del siguiente responde PERIOD_OUT_OF_RANGE")
    void periodoFueraDeRango() {
        YearMonth far = thisMonth.plusMonths(2);
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)", far.getYear(),
                far.getMonthValue(), Date.valueOf(far.atDay(10)));

        Errors.verify(staff.get(previewUrl(thisMonth.minusMonths(1))), 409, "PERIOD_OUT_OF_RANGE");
        Errors.verify(staff.get(previewUrl(far)), 409, "PERIOD_OUT_OF_RANGE");
    }

    @Test
    @DisplayName("Mes siguiente sin crear: si el mes siguiente no tiene período, responde PERIOD_NOT_FOUND")
    void mesSiguienteSinCrear() {
        YearMonth next = thisMonth.plusMonths(1);
        jdbc.update("DELETE FROM billing_periods WHERE year = ? AND month = ?", next.getYear(), next.getMonthValue());

        Errors.verify(staff.get(previewUrl(next)), 404, "PERIOD_NOT_FOUND");
    }

    // ------------------------------------------------------------------
    //  Disparar la generación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Confirmación antes de emitir: la previa dice cuántos cargos y por qué total, lo mismo que emite la generación")
    void confirmacionAntesDeEmitir() {
        enroll(adult("Juana", "Peralta"), sub14, null);
        enroll(cadet("Tomás", "Benítez"), sub14, null);
        enroll(adult("Rosa", "Luna"), sub14, halfMonth);
        long issued = adult("Pedro", "Gómez");
        insertCharge(issued, thisMonth, "MEMBERSHIP", null, activoFee, "PENDING");
        long lifetime = createCategory("Vitalicio", null, null, categoryAccount);
        price(membershipConcept(lifetime), "0", today.minusYears(1));
        member("Norma", "Giménez", LocalDate.of(1940, 5, 1), lifetime);

        String body = preview(thisMonth);
        int count = JsonPath.<Integer>read(body, "$.membership.count") + JsonPath.<Integer>read(body, "$.activity.count");
        BigDecimal total = amount(body, "$.membership.total").add(amount(body, "$.activity.total"));
        HttpResponse<String> generated = generate(thisMonth);

        assertThat(generated.statusCode()).as(generated.body()).isEqualTo(200);
        assertThat((Integer) JsonPath.read(generated.body(), "$.issued")).isEqualTo(count).isEqualTo(6);
        assertThat(amount(generated.body(), "$.totalAmount")).isEqualByComparingTo(total).isEqualByComparingTo("78500");
    }

    @Test
    @DisplayName("No se puede generar con faltantes: readyToGenerate es false, y la generación rechaza exactamente esos faltantes")
    void noSePuedeGenerarConFaltantes() {
        long sub16 = createGroup(volley, "Sub-16", groupAccount, allMonths());
        activityConcept(sub16, null, null, true, true);
        enroll(adult("Juana", "Peralta"), sub16, null);
        member("Lucas", "Sosa", today.minusYears(14), cadete);
        member("Lucía", "Acosta", today.minusYears(30), cadete);

        String body = preview(thisMonth);
        HttpResponse<String> rejected = generate(thisMonth);

        assertThat((Boolean) JsonPath.read(body, "$.readyToGenerate")).isFalse();
        Errors.verify(rejected, 409, "MISSING_BILLING_DATA");
        for (String list : List.of("missingPrice", "missingAccount", "minorsWithoutGuardian", "pendingReclassification")) {
            assertThat(JsonPath.<List<Object>>read(body, "$." + list)).as(list)
                    .isEqualTo(JsonPath.<List<Object>>read(rejected.body(), "$.details." + list));
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada, permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Revisar no emite: después de revisar varias veces no hay ningún cargo")
    void revisarNoEmite() {
        enroll(adult("Juana", "Peralta"), sub14, null);
        enroll(cadet("Tomás", "Benítez"), sub14, null);

        preview(thisMonth);
        preview(thisMonth.plusMonths(1));
        preview(thisMonth);

        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Revisar no marca el período: sigue abierto y sin fecha de generación")
    void revisarNoMarcaElPeriodo() {
        adult("Juana", "Peralta");

        String body = preview(thisMonth);

        assertThat((String) JsonPath.read(body, "$.period.status")).isEqualTo("OPEN");
        assertThat(jdbc.queryForMap("SELECT status::text AS status, generated_at FROM billing_periods WHERE id = ?",
                periodId(thisMonth))).containsEntry("status", "OPEN").containsEntry("generated_at", null);
    }

    @Test
    @DisplayName("Secretaría y administrador: los dos ven la previa; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        adult("Juana", "Peralta");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        assertThat(loggedIn("admin@gmail.com").get(previewUrl(thisMonth)).statusCode()).isEqualTo(200);
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(loggedIn(email).get(previewUrl(thisMonth)), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(previewUrl(thisMonth)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de la previa
    // ------------------------------------------------------------------

    private static String previewUrl(YearMonth month) {
        return "/api/billing-periods/" + month.getYear() + "/" + month.getMonthValue() + "/preview";
    }

    private String preview(YearMonth month) {
        HttpResponse<String> response = staff.get(previewUrl(month));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    /** La cantidad bajo ese concepto en el detalle, o cero si no figura. */
    private static int countOf(String body, long conceptId) {
        List<Integer> counts = JsonPath.read(body, "$.concepts[?(@.conceptId == " + conceptId + ")].count");
        return counts.isEmpty() ? 0 : counts.get(0);
    }

    private static BigDecimal amount(String body, String path) {
        Object value = JsonPath.read(body, path);
        if (value instanceof List<?> list) {
            assertThat(list).as(path).hasSize(1);
            value = list.get(0);
        }
        return new BigDecimal(value.toString());
    }

    private static List<BigDecimal> amounts(String body, String path) {
        List<Object> values = JsonPath.read(body, path);
        return values.stream().map(value -> {
            BigDecimal number = new BigDecimal(value.toString()).stripTrailingZeros();
            return number.scale() < 0 ? number.setScale(0) : number;
        }).toList();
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
