package ar.org.centroblancoynegro.gestion.evaluacion.us103;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-103 · Listar los cobros de un grupo.
 *
 * Son de caja negra: preparan los datos con SQL directo (pagos con sus cargos
 * de actividad) y consultan la aplicación solo por HTTP. El Excel se abre con POI.
 * Casi todos los casos usan julio de 2026, un mes cerrado y conocido; los que
 * hablan del «mes en curso» usan la fecha de hoy del club.
 * El selector, el «se me informa» de sin cobros y la tarjeta del encabezado
 * como se ven en pantalla van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-103 · Listar los cobros de un grupo")
class US103CobrosDeUnGrupoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final YearMonth JULY = YearMonth.of(2026, 7);

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long account;

    long category;

    long membershipConcept;

    long volley;

    long volleyConcept;

    /** Media cuota del mismo grupo de vóley: otro concepto del grupo. */
    long volleyHalfConcept;

    long swimming;

    long swimmingConcept;

    long basket;

    long basketConcept;

    /** El profesor de vóley (titular) y natación (ayudante); básquet es de otra profesora. */
    long costa;

    long ruiz;

    long cash;

    long debitMethod;

    long box;

    int nextNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextNumber = 1;

        account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('4.1.1.01.001', 'Cuotas', 'INCOME', true, true) RETURNING id", Long.class);
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, account);
        membershipConcept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, "
                + "is_default) VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        volley = group("Vóley", "Sub-18");
        volleyConcept = activityConcept(volley, true, null);
        volleyHalfConcept = activityConcept(volley, false, "Media cuota");
        swimming = group("Natación", "Adultos");
        swimmingConcept = activityConcept(swimming, true, null);
        basket = group("Básquet", "Primera");
        basketConcept = activityConcept(basket, true, null);

        costa = teacher("Hernán", "Costa");
        ruiz = teacher("Vanina", "Ruiz");
        assign(volley, costa, "HEAD");
        assign(swimming, costa, "ASSISTANT");
        assign(basket, ruiz, "HEAD");

        long asset = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET', true, true) RETURNING id", Long.class);
        box = jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                + "VALUES ('CAJA', 'Caja', 'CASH', ?) RETURNING id", Long.class, asset);
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);
        debitMethod = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('DEBIT', 'Débito automático', 'CASH') RETURNING id", Long.class);
    }

    // ------------------------------------------------------------------
    //  Elegir qué ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Mes por defecto: sin mes viene el mes en curso; un cobro del mes pasado no entra")
    void mesPorDefecto() {
        long juana = member("Juana", "Peralta");
        long now = activity(juana, YearMonth.from(today), volley, volleyConcept, "12000");
        long before = activity(juana, YearMonth.from(today).minusMonths(1), volley, volleyConcept, "12000");
        pay(today, "S", now);
        pay(today.withDayOfMonth(1).minusDays(1), "S", before);

        String body = staff.get(groupUrl(volley)).body();

        assertThat((String) JsonPath.read(body, "$.month")).isEqualTo(YearMonth.from(today).toString());
        assertThat(chargeIds(body, "$.items")).containsExactly(now);
    }

    @Test
    @DisplayName("Elegir el mes: con month=2026-07 vienen los cobros de julio")
    void elegirElMes() {
        long juana = member("Juana", "Peralta");
        long july = activity(juana, JULY, volley, volleyConcept, "12000");
        long august = activity(juana, JULY.plusMonths(1), volley, volleyConcept, "12000");
        pay(JULY.atDay(10), "S", july);
        pay(JULY.plusMonths(1).atDay(10), "S", august);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat((String) JsonPath.read(body, "$.month")).isEqualTo("2026-07");
        assertThat(chargeIds(body, "$.items")).containsExactly(july);
    }

    @Test
    @DisplayName("Grupos del profesor: ofrece los grupos que da hoy, como titular y como ayudante, con su rol")
    void gruposDelProfesor() {
        String body = staff.get(teacherUrl(costa) + "?month=2026-07").body();

        assertThat((List<Integer>) JsonPath.read(body, "$.teacherGroups[*].id"))
                .containsExactlyInAnyOrder((int) volley, (int) swimming);
        assertThat((List<String>) JsonPath.read(body, "$.teacherGroups[?(@.id == " + volley + ")].role"))
                .containsExactly("HEAD");
        assertThat((List<String>) JsonPath.read(body, "$.teacherGroups[?(@.id == " + swimming + ")].role"))
                .containsExactly("ASSISTANT");
    }

    @Test
    @DisplayName("Desde el grupo: se consulta el grupo aunque lo dé otro profesor, con los profesores que lo dan hoy")
    void desdeElGrupo() {
        long juana = member("Juana", "Peralta");
        long charge = activity(juana, JULY, basket, basketConcept, "11000");
        pay(JULY.atDay(10), "S", charge);

        String body = staff.get(groupUrl(basket) + "?month=2026-07").body();

        assertThat(((Number) JsonPath.read(body, "$.group.id")).longValue()).isEqualTo(basket);
        assertThat((List<String>) JsonPath.read(body, "$.teachers[*].lastName")).containsExactly("Ruiz");
        assertThat(chargeIds(body, "$.items")).containsExactly(charge);
    }

    @Test
    @DisplayName("Grupos del profesor: pedir un grupo que el profesor no da responde VALIDATION_ERROR en groupIds")
    void grupoQueNoDa() {
        HttpResponse<String> response = staff.get(teacherUrl(costa) + "?month=2026-07&groupIds=" + basket);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("groupIds");
    }

    @Test
    @DisplayName("Cada grupo por separado: con dos grupos elegidos vienen dos listados, cada uno con su total")
    void cadaGrupoPorSeparado() {
        long juana = member("Juana", "Peralta");
        long v = activity(juana, JULY, volley, volleyConcept, "12000");
        long s = activity(juana, JULY, swimming, swimmingConcept, "9000");
        pay(JULY.atDay(10), "S", v);
        pay(JULY.atDay(11), "S", s);

        String body = staff.get(teacherUrl(costa) + "?month=2026-07&groupIds=" + volley + "," + swimming).body();

        assertThat((List<Object>) JsonPath.read(body, "$.groups")).hasSize(2);
        assertThat(amount(body, "$.groups[?(@.group.id == " + volley + ")].totalAmount")).isEqualByComparingTo("12000");
        assertThat(amount(body, "$.groups[?(@.group.id == " + swimming + ")].totalAmount")).isEqualByComparingTo("9000");
        assertThat(chargeIds(body, "$.groups[?(@.group.id == " + volley + ")].items[*]")).containsExactly(v);
    }

    // ------------------------------------------------------------------
    //  Qué entra
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Por fecha de pago: una cuota de marzo pagada en julio está en julio y no en marzo")
    void porFechaDePago() {
        long juana = member("Juana", "Peralta");
        long march = activity(juana, YearMonth.of(2026, 3), volley, volleyConcept, "12000");
        pay(JULY.atDay(15), "S", march);

        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-07").body(), "$.items")).containsExactly(march);
        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-03").body(), "$.items")).isEmpty();
    }

    @Test
    @DisplayName("Bordes del mes: un cobro del 31/07 entra en julio; uno del 01/08 no")
    void bordesDelMes() {
        long juana = member("Juana", "Peralta");
        long last = activity(juana, JULY, volley, volleyConcept, "12000");
        long next = activity(juana, JULY.plusMonths(1), volley, volleyConcept, "12000");
        pay(JULY.atEndOfMonth(), "S", last);
        pay(JULY.plusMonths(1).atDay(1), "S", next);

        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-07").body(), "$.items")).containsExactly(last);
    }

    @Test
    @DisplayName("Solo la actividad del grupo: de un recibo con cuota, vóley y natación, en vóley aparece solo el de vóley")
    void soloLaActividadDelGrupo() {
        long juana = member("Juana", "Peralta");
        long fee = charge(juana, JULY, "MEMBERSHIP", null, membershipConcept, "8500");
        long v = activity(juana, JULY, volley, volleyConcept, "12000");
        long s = activity(juana, JULY, swimming, swimmingConcept, "9000");
        pay(JULY.atDay(10), "S", fee, v, s);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat(chargeIds(body, "$.items")).containsExactly(v);
        assertThat(amount(body, "$.items[0].amount")).isEqualByComparingTo("12000");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Variantes del grupo: un cobro de media cuota del grupo también aparece, con su importe")
    void variantesDelGrupo() {
        long juana = member("Juana", "Peralta");
        long pedro = member("Pedro", "Pereyra");
        long full = activity(juana, JULY, volley, volleyConcept, "12000");
        long half = activity(pedro, JULY, volley, volleyHalfConcept, "6000");
        pay(JULY.atDay(10), "S", full);
        pay(JULY.atDay(10), "S", half);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat(chargeIds(body, "$.items")).containsExactlyInAnyOrder(full, half);
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Cualquier vía de cobro: en el club, por cobrador y por débito automático, aparecen los tres")
    void cualquierViaDeCobro() {
        long a = activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000");
        long b = activity(member("Pedro", "Pereyra"), JULY, volley, volleyConcept, "12000");
        long c = activity(member("Rosa", "Quiroga"), JULY, volley, volleyConcept, "12000");
        pay(JULY.atDay(5), "S", a);
        pay(JULY.atDay(6), "C", b);
        payWith(JULY.atDay(7), "S", debitMethod, c);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat(chargeIds(body, "$.items")).containsExactlyInAnyOrder(a, b, c);
    }

    @Test
    @DisplayName("Anulados no: el cargo de un pago anulado no aparece")
    void anuladosNo() {
        long ok = activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000");
        long voided = activity(member("Pedro", "Pereyra"), JULY, volley, volleyConcept, "12000");
        pay(JULY.atDay(5), "S", ok);
        long payment = pay(JULY.atDay(6), "S", voided);
        cancel(payment);

        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-07").body(), "$.items")).containsExactly(ok);
    }

    @Test
    @DisplayName("Datos actualizados: un pago anulado después de mirar el listado ya no aparece al volver a abrirlo")
    void datosActualizados() {
        long charge = activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000");
        long payment = pay(JULY.atDay(5), "S", charge);
        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-07").body(), "$.items")).containsExactly(charge);

        cancel(payment);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();
        assertThat(chargeIds(body, "$.items")).isEmpty();
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Detalle de cada fila: fecha de pago, mes abonado, nombre y apellido del socio e importe")
    void detalleDeCadaFila() {
        long juana = member("Juana", "Peralta");
        long charge = activity(juana, JULY, volley, volleyConcept, "12000");
        pay(JULY.atDay(10), "S", charge);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat((String) JsonPath.read(body, "$.items[0].paidOn")).isEqualTo("2026-07-10");
        assertThat((Integer) JsonPath.read(body, "$.items[0].period.year")).isEqualTo(2026);
        assertThat((Integer) JsonPath.read(body, "$.items[0].period.month")).isEqualTo(7);
        assertThat(((Number) JsonPath.read(body, "$.items[0].member.id")).longValue()).isEqualTo(juana);
        assertThat((String) JsonPath.read(body, "$.items[0].member.firstName")).isEqualTo("Juana");
        assertThat((String) JsonPath.read(body, "$.items[0].member.lastName")).isEqualTo("Peralta");
        assertThat(amount(body, "$.items[0].amount")).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Mes abonado: una cuota atrasada y una adelantada muestran el mes del cargo, no el del pago")
    void mesAbonado() {
        long juana = member("Juana", "Peralta");
        long late = activity(juana, YearMonth.of(2026, 5), volley, volleyConcept, "12000");
        long early = activity(juana, YearMonth.of(2026, 9), volley, volleyConcept, "12000");
        pay(JULY.atDay(10), "S", late, early);

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat((Integer) item(body, late, "period.month")).isEqualTo(5);
        assertThat((Integer) item(body, early, "period.month")).isEqualTo(9);
    }

    @Test
    @DisplayName("Orden: por fecha de pago y, dentro de una misma fecha, por apellido")
    void orden() {
        long sosa = activity(member("Camila", "Sosa"), JULY, volley, volleyConcept, "12000");
        long duarte = activity(member("Micaela", "Duarte"), JULY, volley, volleyConcept, "12000");
        long rios = activity(member("Julián", "Ríos"), JULY, volley, volleyConcept, "12000");
        long abad = activity(member("Luis", "Abad"), JULY, volley, volleyConcept, "12000");
        pay(JULY.atDay(12), "S", sosa);
        pay(JULY.atDay(12), "S", duarte);
        pay(JULY.atDay(3), "S", rios);
        pay(JULY.atDay(20), "S", abad);

        assertThat(chargeIds(staff.get(groupUrl(volley) + "?month=2026-07").body(), "$.items"))
                .containsExactly(rios, duarte, sosa, abad);
    }

    @Test
    @DisplayName("Total: la suma de los importes y la cantidad de cobros del grupo")
    void total() {
        pay(JULY.atDay(5), "S", activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000"));
        pay(JULY.atDay(6), "S", activity(member("Pedro", "Pereyra"), JULY, volley, volleyHalfConcept, "6000"));
        pay(JULY.atDay(7), "S", activity(member("Rosa", "Quiroga"), JULY, volley, volleyConcept, "12500"));

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();

        assertThat((Integer) JsonPath.read(body, "$.count")).isEqualTo(3);
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("30500");
    }

    @Test
    @DisplayName("Sin cobros: un grupo sin cobros en el mes responde 200 con la lista vacía, cantidad y total en cero")
    void sinCobros() {
        HttpResponse<String> response = staff.get(groupUrl(volley) + "?month=2026-07");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(chargeIds(response.body(), "$.items")).isEmpty();
        assertThat((Integer) JsonPath.read(response.body(), "$.count")).isZero();
        assertThat(amount(response.body(), "$.totalAmount")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Cobrado este mes: sin mes ni grupos, el total del profesor suma el mes en curso de todos sus grupos")
    void cobradoEsteMes() {
        long juana = member("Juana", "Peralta");
        YearMonth current = YearMonth.from(today);
        pay(today, "S", activity(juana, current, volley, volleyConcept, "12000"));
        pay(today, "S", activity(juana, current, swimming, swimmingConcept, "9000"));
        pay(today, "S", activity(juana, current, basket, basketConcept, "11000"));
        pay(current.atDay(1).minusDays(1), "S", activity(juana, current.minusMonths(1), volley, volleyConcept, "12000"));

        String body = staff.get(teacherUrl(costa)).body();

        assertThat((String) JsonPath.read(body, "$.month")).isEqualTo(current.toString());
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("21000");
    }

    // ------------------------------------------------------------------
    //  Exportar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Exportar: desde el profesor, una hoja por grupo con su nombre, el profesor, el mes, las filas y el total")
    void exportar() throws IOException {
        long juana = member("Juana", "Peralta");
        long pedro = member("Pedro", "Pereyra");
        pay(JULY.atDay(10), "S", activity(juana, JULY, volley, volleyConcept, "12000"));
        pay(JULY.atDay(11), "S", activity(pedro, JULY, volley, volleyConcept, "12000"));
        pay(JULY.atDay(12), "S", activity(juana, JULY, swimming, swimmingConcept, "9000"));

        try (Workbook workbook = excel(teacherUrl(costa) + "/export?month=2026-07&groupIds=" + volley + "," + swimming)) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
            Sheet volleySheet = sheetMentioning(workbook, "Sub-18");
            Sheet swimSheet = sheetMentioning(workbook, "Adultos");
            assertThat(header(volleySheet)).contains("Costa").containsAnyOf("07/2026", "2026-07", "julio", "Julio");
            assertThat(rows(volleySheet)).hasSize(2);
            assertThat(rows(swimSheet)).hasSize(1);
            assertThat(totalBelow(volleySheet)).isEqualByComparingTo("24000");
            assertThat(totalBelow(swimSheet)).isEqualByComparingTo("9000");
        }
    }

    @Test
    @DisplayName("Profesor en la planilla: desde el grupo lleva los profesores que lo dan hoy, o «Sin profesor asignado»")
    void profesorEnLaPlanilla() throws IOException {
        assign(volley, ruiz, "ASSISTANT");
        long orphan = group("Hockey", "Mamis");
        activityConcept(orphan, true, null);
        pay(JULY.atDay(10), "S", activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000"));

        try (Workbook both = excel(groupUrl(volley) + "/export?month=2026-07");
             Workbook none = excel(groupUrl(orphan) + "/export?month=2026-07")) {
            assertThat(header(both.getSheetAt(0))).contains("Costa", "Ruiz");
            assertThat(header(none.getSheetAt(0))).contains("Sin profesor asignado");
        }
    }

    @Test
    @DisplayName("Nombre del archivo: se descarga como cobros-2026-07.xlsx, con el mes elegido")
    void nombreDelArchivo() {
        HttpResponse<byte[]> fromGroup = files().get(groupUrl(volley) + "/export?month=2026-07");
        HttpResponse<byte[]> fromTeacher = files().get(teacherUrl(costa) + "/export?month=2026-07");

        for (HttpResponse<byte[]> response : List.of(fromGroup, fromTeacher)) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith(XLSX));
            assertThat(response.headers().firstValue("Content-Disposition"))
                    .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains("cobros-2026-07.xlsx"));
        }
    }

    @Test
    @DisplayName("Lo exportado es lo que se ve: las filas del Excel son las del listado, en el mismo orden y con los mismos importes")
    void loExportadoEsLoQueSeVe() throws IOException {
        pay(JULY.atDay(12), "S", activity(member("Camila", "Sosa"), JULY, volley, volleyConcept, "12000"));
        pay(JULY.atDay(3), "S", activity(member("Julián", "Ríos"), JULY, volley, volleyHalfConcept, "6000"));
        pay(JULY.atDay(12), "S", activity(member("Micaela", "Duarte"), JULY, volley, volleyConcept, "12500"));

        String body = staff.get(groupUrl(volley) + "?month=2026-07").body();
        List<String> lastNames = JsonPath.read(body, "$.items[*].member.lastName");
        List<Object> amounts = JsonPath.read(body, "$.items[*].amount");

        try (Workbook workbook = excel(groupUrl(volley) + "/export?month=2026-07")) {
            List<List<Object>> rows = rows(workbook.getSheetAt(0));
            assertThat(rows).hasSize(lastNames.size());
            for (int i = 0; i < rows.size(); i++) {
                assertThat((String) rows.get(i).get(0)).as("socio de la fila %d", i).contains(lastNames.get(i));
                assertThat(new BigDecimal(rows.get(i).get(3).toString()))
                        .isEqualByComparingTo(new BigDecimal(amounts.get(i).toString()));
            }
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada, permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de mirar y exportar, pagos y cargos quedan exactamente igual")
    void consultarNoModifica() throws IOException {
        pay(JULY.atDay(10), "S", activity(member("Juana", "Peralta"), JULY, volley, volleyConcept, "12000"));
        String snapshot = "SELECT 'c' || id, status::text, amount::text, payment_id::text FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text, receipt_number FROM payments ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        staff.get(groupUrl(volley) + "?month=2026-07");
        staff.get(teacherUrl(costa) + "?month=2026-07");
        excel(groupUrl(volley) + "/export?month=2026-07").close();
        excel(teacherUrl(costa) + "/export?month=2026-07").close();

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
    }

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver ni exportar; el administrador sí")
    void soloSecretariaYAdministrador() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");
        Client admin = loggedIn("admin@gmail.com");

        for (String url : List.of(groupUrl(volley), teacherUrl(costa), groupUrl(volley) + "/export",
                teacherUrl(costa) + "/export")) {
            Errors.verify(accountant.get(url + "?month=2026-07"), 403, "FORBIDDEN");
        }
        assertThat(admin.get(groupUrl(volley) + "?month=2026-07").statusCode()).isEqualTo(200);
        assertThat(admin.get(teacherUrl(costa) + "?month=2026-07").statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Inexistentes: un profesor o un grupo que no existe responde TEACHER_NOT_FOUND o GROUP_NOT_FOUND")
    void inexistentes() {
        Errors.verify(staff.get(teacherUrl(9999) + "?month=2026-07"), 404, "TEACHER_NOT_FOUND");
        Errors.verify(staff.get(groupUrl(9999) + "?month=2026-07"), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Mes inválido: un mes que no es AAAA-MM responde VALIDATION_ERROR en month")
    void mesInvalido() {
        for (String month : List.of("2026-13", "julio")) {
            HttpResponse<String> response = staff.get(groupUrl(volley) + "?month=" + month);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(month).contains("month");
        }
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(groupUrl(volley)), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(teacherUrl(costa)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String groupUrl(long groupId) {
        return "/api/discipline-groups/" + groupId + "/collections";
    }

    private static String teacherUrl(long teacherId) {
        return "/api/teachers/" + teacherId + "/collections";
    }

    private static List<Long> chargeIds(String body, String itemsPath) {
        String items = itemsPath.endsWith("]") ? itemsPath : itemsPath + "[*]";
        List<Number> ids = JsonPath.read(body, items + ".chargeId");
        return ids.stream().map(Number::longValue).toList();
    }

    private static BigDecimal amount(String body, String path) {
        Object value = JsonPath.read(body, path);
        if (value instanceof List<?> list) {
            assertThat(list).as(path).hasSize(1);
            value = list.get(0);
        }
        return new BigDecimal(value.toString());
    }

    private static Object item(String body, long chargeId, String field) {
        List<Object> values = JsonPath.read(body, "$.items[?(@.chargeId == " + chargeId + ")]." + field);
        assertThat(values).as("cobro del cargo %d", chargeId).hasSize(1);
        return values.get(0);
    }

    // ---- Datos ----

    private long group(String disciplineName, String groupName) {
        List<Long> existing = jdbc.queryForList("SELECT id FROM disciplines WHERE name = ?", Long.class, disciplineName);
        long discipline = existing.isEmpty()
                ? jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                        + "VALUES (?, 'tabler:ball', '#1D4ED8', true) RETURNING id", Long.class, disciplineName)
                : existing.get(0);
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                + "VALUES (?, ?, true, ?) RETURNING id", Long.class, discipline, groupName, account);
    }

    private long activityConcept(long groupId, boolean isDefault, String name) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default, name) "
                + "VALUES ('ACTIVITY', ?, ?, ?) RETURNING id", Long.class, groupId, isDefault, name);
    }

    private long teacher(String firstName, String lastName) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO teachers (person_id, is_active) VALUES (?, true) RETURNING id",
                Long.class, person);
    }

    private void assign(long groupId, long teacherId, String role) {
        jdbc.update("INSERT INTO group_teachers (discipline_group_id, teacher_id, role) VALUES (?, ?, ?::teacher_role)",
                groupId, teacherId, role);
    }

    private long member(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, 10300 + nextNumber++,
                category);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /** Un cargo de actividad del grupo, con su inscripción. */
    private long activity(long memberId, YearMonth month, long groupId, long conceptId, String amount) {
        List<Long> existing = jdbc.queryForList("SELECT id FROM enrollments WHERE member_id = ? "
                + "AND discipline_group_id = ? AND ended_on IS NULL", Long.class, memberId, groupId);
        long enrollment = !existing.isEmpty() ? existing.get(0)
                : jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, concept_id, "
                                      + "enrolled_on) VALUES (?, ?, ?, DATE '2025-03-01') RETURNING id", Long.class, memberId,
                groupId, conceptId);
        return charge(memberId, month, "ACTIVITY", enrollment, conceptId, amount);
    }

    private long charge(long memberId, YearMonth month, String type, Long enrollmentId, long conceptId, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, ?::charge_type, ?, ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period(month),
                memberId, person, type, enrollmentId, conceptId, "Cargo " + month, new BigDecimal(amount), account);
    }

    /** Un pago vigente en efectivo, con la serie dada (S secretaría, C cobrador), que cubre esos cargos. */
    private long pay(LocalDate paidOn, String series, long... chargeIds) {
        return payWith(paidOn, series, cash, chargeIds);
    }

    private long payWith(LocalDate paidOn, String series, long methodId, long... chargeIds) {
        String ids = java.util.Arrays.stream(chargeIds).mapToObj(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES (?, ?, ?, ?, (SELECT sum(amount) FROM charges WHERE id IN (" + ids
                + "))) RETURNING id", Long.class, series + "-" + String.format("%06d", nextNumber++), methodId, box,
                Date.valueOf(paidOn));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id IN (" + ids + ")", payment);
        return payment;
    }

    /** Anula el pago como lo hace la US-52: el pago queda anulado y sus cargos vuelven a pendiente. */
    private void cancel(long paymentId) {
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE payment_id = ?", paymentId);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = paid_on, cancelled_reason = 'Error' "
                + "WHERE id = ?", paymentId);
    }

    // ---- Excel ----

    private Workbook excel(String path) throws IOException {
        HttpResponse<byte[]> response = files().get(path);
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        return new XSSFWorkbook(new ByteArrayInputStream(response.body()));
    }

    /** La fila de encabezados de columnas: la primera cuya primera celda dice «Socio». */
    private static int headerRow(Sheet sheet) {
        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row != null && "Socio".equalsIgnoreCase(text(row.getCell(0)).trim())) {
                return r;
            }
        }
        throw new AssertionError("La hoja «" + sheet.getSheetName() + "» no tiene la fila de encabezados con «Socio»");
    }

    /** Todo el texto que está arriba de la fila de encabezados (grupo, profesor, mes), más el nombre de la hoja. */
    private static String header(Sheet sheet) {
        StringBuilder text = new StringBuilder(sheet.getSheetName()).append(' ');
        int first = headerRow(sheet);
        int last = first + rows(sheet).size() + 1;
        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            boolean inTable = r >= first && r <= last;
            for (Cell cell : row) {
                if (!inTable || cell.getColumnIndex() > 3) {
                    text.append(text(cell)).append(' ');
                }
            }
        }
        return text.toString();
    }

    /** Las filas de cobros: desde abajo del encabezado hasta la primera fila que no tiene un importe y un socio. */
    private static List<List<Object>> rows(Sheet sheet) {
        List<List<Object>> rows = new ArrayList<>();
        for (int r = headerRow(sheet) + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null || text(row.getCell(0)).isBlank() || text(row.getCell(0)).toLowerCase().startsWith("total")) {
                break;
            }
            Cell amount = row.getCell(3);
            List<Object> values = new ArrayList<>();
            values.add(text(row.getCell(0)));
            values.add(text(row.getCell(1)));
            values.add(text(row.getCell(2)));
            values.add(amount != null && amount.getCellType() == CellType.NUMERIC
                    ? BigDecimal.valueOf(amount.getNumericCellValue())
                    : new BigDecimal(text(amount).replace("$", "").replace(".", "").replace(",", ".").trim()));
            rows.add(values);
        }
        return rows;
    }

    /** El total: el mayor número que aparece debajo de las filas de cobros. */
    private static BigDecimal totalBelow(Sheet sheet) {
        int from = headerRow(sheet) + 1 + rows(sheet).size();
        BigDecimal total = null;
        for (int r = from; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            for (Cell cell : row) {
                if (cell.getCellType() == CellType.NUMERIC && !DateUtil.isCellDateFormatted(cell)) {
                    BigDecimal value = BigDecimal.valueOf(cell.getNumericCellValue());
                    total = total == null || value.compareTo(total) > 0 ? value : total;
                }
            }
        }
        assertThat(total).as("total al pie de «%s»", sheet.getSheetName()).isNotNull();
        return total;
    }

    private static Sheet sheetMentioning(Workbook workbook, String text) {
        for (Sheet sheet : workbook) {
            if (header(sheet).contains(text)) {
                return sheet;
            }
        }
        throw new AssertionError("Ninguna hoja menciona «" + text + "»");
    }

    private static String text(Cell cell) {
        return cell == null ? "" : new DataFormatter().formatCellValue(cell);
    }

    // ---- Descargas ----

    private Downloader files() {
        return new Downloader("secretaria@gmail.com");
    }

    /**
     * Baja archivos con su propia sesión: entra por el mismo formulario que el navegador
     * (con el token CSRF de la cookie XSRF-TOKEN) y lee la respuesta como bytes.
     */
    private final class Downloader {

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);

        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

        Downloader(String email) {
            send(HttpRequest.newBuilder(uri("/api/auth/me")).GET().build(), HttpResponse.BodyHandlers.discarding());
            String token = cookies.getCookieStore().getCookies().stream()
                    .filter(c -> c.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElse("");
            String form = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password="
                    + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            HttpResponse<Void> login = send(HttpRequest.newBuilder(uri("/api/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-XSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.discarding());
            assertThat(login.statusCode()).as("ingreso de %s", email).isEqualTo(204);
        }

        HttpResponse<byte[]> get(String path) {
            return send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        private URI uri(String path) {
            return URI.create("http://localhost:" + port + path);
        }

        private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            try {
                return http.send(request, handler);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
