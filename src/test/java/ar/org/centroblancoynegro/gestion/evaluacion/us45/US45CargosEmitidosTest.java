package ar.org.centroblancoynegro.gestion.evaluacion.us45;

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
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-45 · Ver y buscar cargos emitidos.
 *
 * Son de caja negra: preparan los datos con SQL directo y consultan la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cómo se dibujan las agrupaciones, el estado vacío y a dónde llevan las
 * acciones son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-45 · Ver y buscar cargos emitidos")
class US45CargosEmitidosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/charges";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    YearMonth thisMonth;

    long account;

    long adult;

    long cadet;

    /** Período del mes actual y del mes anterior. */
    long current;

    long previous;

    long adultFee;

    long cadetFee;

    long insurance;

    long volleyball;

    long basketball;

    /** Grupos de vóley y de básquet, con su concepto de actividad. */
    long volleyGroup;

    long volleyConcept;

    long basketGroup;

    long basketConcept;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, inscripciones, débitos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        thisMonth = YearMonth.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 4500;

        account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        adult = category("Activo");
        cadet = category("Cadete");
        adultFee = membershipConcept(adult);
        cadetFee = membershipConcept(cadet);
        insurance = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'SEG', 'Seguro deportivo', ?) RETURNING id", Long.class, account);
        volleyball = discipline("Vóley");
        basketball = discipline("Básquet");
        volleyGroup = group(volleyball, "Sub-18");
        volleyConcept = activityConcept(volleyGroup);
        basketGroup = group(basketball, "Primera");
        basketConcept = activityConcept(basketGroup);
        current = period(thisMonth);
        previous = period(thisMonth.minusMonths(1));
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: sin filtros trae solo los cargos del período del mes actual, agrupados en orden: cuota, actividades por disciplina, esporádicos")
    void listado() {
        long juana = member("Juana", "Peralta", adult);
        membership(juana, current);
        insuranceCharge(juana, current);
        activity(juana, current, volleyGroup, volleyConcept);
        activity(juana, current, basketGroup, basketConcept);
        membership(juana, previous);

        String body = staff.get(URL).body();

        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(4);
        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].period.id")).containsOnly((int) current);
        assertThat((List<String>) JsonPath.read(body, "$.groups[*].chargeType"))
                .containsExactly("MEMBERSHIP", "ACTIVITY", "ACTIVITY", "OTHER");
        assertThat((List<String>) JsonPath.read(body, "$.groups[1:3].discipline.name"))
                .containsExactly("Básquet", "Vóley");
        assertThat((List<String>) JsonPath.read(body, "$.items[*].group.chargeType"))
                .containsExactly("MEMBERSHIP", "ACTIVITY", "ACTIVITY", "OTHER");
        assertThat((List<String>) JsonPath.read(body, "$.items[1:3].group.discipline.name"))
                .containsExactly("Básquet", "Vóley");
    }

    @Test
    @DisplayName("Detalle de cada cargo: socio, período, concepto, importe, estado y fecha de emisión en la zona del club")
    void detalleDeCadaCargo() {
        long juana = member("Juana", "Peralta", adult);
        long charge = membership(juana, current);
        // 23:30 en Buenos Aires ya es el día siguiente en UTC: tiene que mostrarse el día del club.
        LocalDate issued = thisMonth.atDay(2);
        jdbc.update("UPDATE charges SET created_at = (?::date + TIME '23:30') AT TIME ZONE 'America/Argentina/Buenos_Aires' "
                + "WHERE id = ?", issued.toString(), charge);

        String body = staff.get(URL).body();

        assertThat(((Number) JsonPath.read(body, "$.items[0].id")).longValue()).isEqualTo(charge);
        assertThat((String) JsonPath.read(body, "$.items[0].member.lastName")).isEqualTo("Peralta");
        assertThat((String) JsonPath.read(body, "$.items[0].member.firstName")).isEqualTo("Juana");
        assertThat((String) JsonPath.read(body, "$.items[0].member.category.name")).isEqualTo("Activo");
        assertThat((Integer) JsonPath.read(body, "$.items[0].period.year")).isEqualTo(thisMonth.getYear());
        assertThat((Integer) JsonPath.read(body, "$.items[0].period.month")).isEqualTo(thisMonth.getMonthValue());
        assertThat(((Number) JsonPath.read(body, "$.items[0].concept.id")).longValue()).isEqualTo(adultFee);
        assertThat(new BigDecimal(JsonPath.read(body, "$.items[0].amount").toString())).isEqualByComparingTo("8500");
        assertThat((String) JsonPath.read(body, "$.items[0].status")).isEqualTo("PENDING");
        assertThat((String) JsonPath.read(body, "$.items[0].issuedOn")).isEqualTo(issued.toString());
    }

    @Test
    @DisplayName("Orden: dentro de cada agrupación, por apellido y nombre del socio")
    void orden() {
        long sosa = member("Camila", "Sosa", adult);
        long duarteM = member("Micaela", "Duarte", adult);
        long rios = member("Julián", "Ríos", adult);
        long duarteA = member("Ana", "Duarte", adult);
        for (long member : List.of(sosa, duarteM, rios, duarteA)) {
            membership(member, current);
            activity(member, current, volleyGroup, volleyConcept);
        }

        String body = staff.get(URL).body();

        List<String> expected = List.of("Duarte, Ana", "Duarte, Micaela", "Ríos, Julián", "Sosa, Camila");
        List<String> lastNames = JsonPath.read(body, "$.items[*].member.lastName");
        List<String> firstNames = JsonPath.read(body, "$.items[*].member.firstName");
        List<String> names = new ArrayList<>();
        for (int i = 0; i < lastNames.size(); i++) {
            names.add(lastNames.get(i) + ", " + firstNames.get(i));
        }
        assertThat(names.subList(0, 4)).as("cuota societaria").containsExactlyElementsOf(expected);
        assertThat(names.subList(4, 8)).as("vóley").containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("Vencimiento efectivo: con vencimiento propio se ve esa fecha; sin él, la del período")
    void vencimientoEfectivo() {
        long juana = member("Juana", "Peralta", adult);
        long own = membership(juana, current);
        long inherited = insuranceCharge(juana, current);
        LocalDate ownDue = thisMonth.atDay(20);
        jdbc.update("UPDATE charges SET due_date = ? WHERE id = ?", Date.valueOf(ownDue), own);

        String body = staff.get(URL).body();

        assertThat((String) item(body, own, "dueDate")).isEqualTo(ownDue.toString());
        assertThat((Boolean) item(body, own, "hasOwnDueDate")).isTrue();
        assertThat((String) item(body, inherited, "dueDate")).isEqualTo(thisMonth.atDay(10).toString());
        assertThat((Boolean) item(body, inherited, "hasOwnDueDate")).isFalse();
    }

    @Test
    @DisplayName("Cargos anulados: se ven con su fecha y su motivo de anulación")
    void cargosAnulados() {
        long juana = member("Juana", "Peralta", adult);
        long charge = membership(juana, current);
        LocalDate cancelled = thisMonth.atDay(5);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Baja de socio' "
                + "WHERE id = ?", Date.valueOf(cancelled), charge);

        String body = staff.get(URL).body();

        assertThat((String) item(body, charge, "status")).isEqualTo("CANCELLED");
        assertThat((String) item(body, charge, "cancelledOn")).isEqualTo(cancelled.toString());
        assertThat((String) item(body, charge, "cancelledReason")).isEqualTo("Baja de socio");
    }

    @Test
    @DisplayName("A quién se le reclama: se ve la persona guardada en el cargo, aunque no sea el socio")
    void aQuienSeLeReclama() {
        long tomas = member("Tomás", "Ferreyra", cadet);
        long silvia = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Silvia', 'Ferreyra') "
                + "RETURNING id", Long.class);
        long own = membership(tomas, current);
        long other = insuranceCharge(tomas, current);
        jdbc.update("UPDATE charges SET billed_to_person_id = ? WHERE id = ?", silvia, other);

        String body = staff.get(URL).body();

        assertThat(((Number) item(body, other, "billedTo.id")).longValue()).isEqualTo(silvia);
        assertThat((String) item(body, other, "billedTo.firstName")).isEqualTo("Silvia");
        assertThat(((Number) item(body, own, "billedTo.id")).longValue()).isEqualTo(personOf(tomas));
    }

    @Test
    @DisplayName("Totales: el total y cada agrupación suman todo el resultado filtrado, no la página, y sin los anulados")
    void totales() {
        for (int i = 0; i < 27; i++) {
            membership(member("Socio", "Apellido" + String.format("%02d", i), adult), current);
        }
        long juana = member("Juana", "Peralta", adult);
        long cancelled = insuranceCharge(juana, current);
        insuranceCharge(member("Luis", "Medina", adult), current);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Error' WHERE id = ?",
                Date.valueOf(thisMonth.atDay(3)), cancelled);

        String body = staff.get(URL + "?size=25").body();

        assertThat((List<Object>) JsonPath.read(body, "$.items")).hasSize(25);
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(29);
        // 27 cuotas de $8.500 + un seguro de $3.000; el seguro anulado no suma.
        assertThat(new BigDecimal(JsonPath.read(body, "$.totalAmount").toString())).isEqualByComparingTo("232500");
        assertThat(new BigDecimal(JsonPath.read(body, "$.groups[0].totalAmount").toString())).isEqualByComparingTo("229500");
        assertThat((Integer) JsonPath.read(body, "$.groups[0].count")).isEqualTo(27);
        assertThat(new BigDecimal(JsonPath.read(body, "$.groups[1].totalAmount").toString())).isEqualByComparingTo("3000");
    }

    @Test
    @DisplayName("Paginado: la segunda página de 25 trae los cargos que faltan, sin repetir")
    void paginado() {
        for (int i = 0; i < 27; i++) {
            membership(member("Socio", "Apellido" + String.format("%02d", i), adult), current);
        }

        List<Integer> first = JsonPath.read(staff.get(URL + "?size=25&page=0").body(), "$.items[*].id");
        List<Integer> second = JsonPath.read(staff.get(URL + "?size=25&page=1").body(), "$.items[*].id");

        assertThat(first).hasSize(25);
        assertThat(second).hasSize(2).doesNotContainAnyElementsOf(first);
    }

    // ------------------------------------------------------------------
    //  Buscar y filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Buscar por socio: «perez» encuentra a «Pérez» y «RODRIGO» a Rodrigo, sin importar mayúsculas ni acentos")
    void buscarPorSocio() {
        long perez = member("Ana", "Pérez", adult);
        long paz = member("Rodrigo", "Paz", adult);
        membership(perez, current);
        membership(paz, current);

        List<Integer> byLastName = JsonPath.read(staff.get(URL + "?search=perez").body(), "$.items[*].member.id");
        List<Integer> byFirstName = JsonPath.read(staff.get(URL + "?search=RODRIGO").body(), "$.items[*].member.id");

        assertThat(byLastName).containsExactly((int) perez);
        assertThat(byFirstName).containsExactly((int) paz);
    }

    @Test
    @DisplayName("Filtrar por período: con dos períodos trae los de ambos y ninguno de otro")
    void filtrarPorPeriodo() {
        long juana = member("Juana", "Peralta", adult);
        long older = period(thisMonth.minusMonths(2));
        membership(juana, current);
        membership(juana, previous);
        membership(juana, older);

        String body = staff.get(URL + "?periodIds=" + previous + "," + older).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].period.id"))
                .containsExactlyInAnyOrder((int) previous, (int) older);
    }

    @Test
    @DisplayName("Filtrar por estado: con pendientes y anulados no trae los pagados")
    void filtrarPorEstado() {
        long pending = membership(member("Juana", "Peralta", adult), current);
        long cancelled = membership(member("Rodrigo", "Paz", adult), current);
        long paid = membership(member("Laura", "Bentancor", adult), current);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Error' WHERE id = ?",
                Date.valueOf(thisMonth.atDay(3)), cancelled);
        markPaid(paid);

        String body = staff.get(URL + "?statuses=PENDING,CANCELLED").body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].id"))
                .containsExactlyInAnyOrder((int) pending, (int) cancelled);
    }

    @Test
    @DisplayName("Filtrar por concepto: con dos conceptos trae solo los cargos de esos conceptos")
    void filtrarPorConcepto() {
        long juana = member("Juana", "Peralta", adult);
        long fee = membership(juana, current);
        long seguro = insuranceCharge(juana, current);
        activity(juana, current, volleyGroup, volleyConcept);

        String body = staff.get(URL + "?conceptIds=" + adultFee + "," + insurance).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].id")).containsExactlyInAnyOrder((int) fee, (int) seguro);
    }

    @Test
    @DisplayName("Filtrar por disciplina: trae solo los cargos de actividad de sus grupos, también de otro grupo de la misma disciplina")
    void filtrarPorDisciplina() {
        long juana = member("Juana", "Peralta", adult);
        long volleyWomen = group(volleyball, "Primera femenina");
        long womenConcept = activityConcept(volleyWomen);
        membership(juana, current);
        long sub18 = activity(juana, current, volleyGroup, volleyConcept);
        long women = activity(juana, current, volleyWomen, womenConcept);
        activity(juana, current, basketGroup, basketConcept);

        String body = staff.get(URL + "?disciplineId=" + volleyball).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].id")).containsExactlyInAnyOrder((int) sub18, (int) women);
    }

    @Test
    @DisplayName("Filtrar por categoría: usa la categoría actual del socio, no la que tenía al emitirse el cargo")
    void filtrarPorCategoria() {
        long tomas = member("Tomás", "Ferreyra", cadet);
        long juana = member("Juana", "Peralta", adult);
        long tomasCharge = membership(tomas, current);
        membership(juana, current);
        jdbc.update("UPDATE members SET member_category_id = ? WHERE id = ?", adult, tomas);

        List<Integer> adults = JsonPath.read(staff.get(URL + "?categoryId=" + adult).body(), "$.items[*].member.id");
        List<Integer> cadets = JsonPath.read(staff.get(URL + "?categoryId=" + cadet).body(), "$.items[*].id");

        assertThat(adults).containsExactlyInAnyOrder((int) tomas, (int) juana);
        assertThat(cadets).doesNotContain((int) tomasCharge).isEmpty();
    }

    @Test
    @DisplayName("Filtros combinados: búsqueda, período, estado y categoría a la vez")
    void filtrosCombinados() {
        long juana = member("Juana", "Peralta", adult);
        long pedro = member("Pedro", "Peralta", cadet);
        long expected = membership(juana, previous);
        membership(juana, current);
        long paid = insuranceCharge(juana, previous);
        markPaid(paid);
        membership(pedro, previous);
        membership(member("Rosa", "Quiroga", adult), previous);

        String body = staff.get(URL + "?search=peralta&periodIds=" + previous + "&statuses=PENDING&categoryId=" + adult)
                .body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].id")).containsExactly((int) expected);
    }

    @Test
    @DisplayName("Sin resultados: sin cargos que cumplan, la lista viene vacía con total y totales en cero")
    void sinResultados() {
        membership(member("Juana", "Peralta", adult), current);

        HttpResponse<String> response = staff.get(URL + "?search=zzzz");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$.items")).isEmpty();
        assertThat((List<Object>) JsonPath.read(response.body(), "$.groups")).isEmpty();
        assertThat((Integer) JsonPath.read(response.body(), "$.total")).isZero();
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.totalAmount").toString())).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Acciones y lo que no escribe
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acciones accesibles: inDebit marca solo el cargo en un lote presentado sin respuesta (un borrador no)")
    void enDebitoDelMes() {
        long juana = member("Juana", "Peralta", adult);
        long luis = member("Luis", "Medina", adult);
        long presented = membership(juana, current);
        long draft = membership(luis, current);
        debit(presented, "PRESENTED");
        debit(draft, "DRAFT");

        String body = staff.get(URL).body();

        assertThat((Boolean) item(body, presented, "inDebit")).isTrue();
        assertThat((Boolean) item(body, draft, "inDebit")).isFalse();
    }

    @Test
    @DisplayName("Consultar no modifica: después de filtrar y paginar, los cargos quedan exactamente igual")
    void consultarNoModifica() {
        long juana = member("Juana", "Peralta", adult);
        membership(juana, current);
        insuranceCharge(juana, previous);
        String snapshot = "SELECT id, status::text, amount, due_date, payment_id, cancelled_on, cancelled_reason, "
                + "billed_to_person_id FROM charges ORDER BY id";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        staff.get(URL);
        staff.get(URL + "?periodIds=" + previous + "&statuses=PENDING&search=peralta&page=0&size=50");
        staff.get(URL + "?conceptIds=" + insurance + "&categoryId=" + adult);

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Quién lo ve: el contador y el administrador ven el listado, y el contador puede pedir los períodos")
    void quienLoVe() {
        membership(member("Juana", "Peralta", adult), current);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        assertThat(accountant.get(URL).statusCode()).isEqualTo(200);
        assertThat((Integer) JsonPath.read(accountant.get(URL).body(), "$.total")).isEqualTo(1);
        assertThat(accountant.get("/api/billing-periods?year=" + thisMonth.getYear()).statusCode()).isEqualTo(200);
        assertThat(loggedIn("admin@gmail.com").get(URL).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Quién lo ve: otros roles (portero, cobrador) reciben FORBIDDEN")
    void otrosRolesNo() {
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");

        Errors.verify(loggedIn("portero@gmail.com").get(URL), 403, "FORBIDDEN");
        Errors.verify(loggedIn("cobrador@gmail.com").get(URL), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("Filtro inválido: un estado desconocido responde VALIDATION_ERROR en statuses")
    void filtroInvalido() {
        HttpResponse<String> response = staff.get(URL + "?statuses=PENDING,BORRADO");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("statuses");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Un campo del cargo con ese id en la respuesta. */
    private static Object item(String body, long id, String field) {
        List<Object> values = JsonPath.read(body, "$.items[?(@.id == " + id + ")]." + field);
        assertThat(values).as("cargo %d en la respuesta", id).hasSize(1);
        return values.get(0);
    }

    private long category(String name) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES (?, true, ?) RETURNING id", Long.class, name, account);
    }

    private long membershipConcept(long categoryId) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, categoryId);
    }

    private long discipline(String name) {
        return jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES (?, 'tabler:ball', '#1D4ED8', true) RETURNING id", Long.class, name);
    }

    private long group(long disciplineId, String name) {
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                + "VALUES (?, ?, true, ?) RETURNING id", Long.class, disciplineId, name, account);
    }

    private long activityConcept(long groupId) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, groupId);
    }

    private long period(YearMonth month) {
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
    }

    private long member(String firstName, String lastName, long categoryId) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, nextMemberNumber++,
                categoryId);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    /** La cuota societaria del socio, de $8.500, con el concepto de su categoría actual. */
    private long membership(long memberId, long periodId) {
        long concept = jdbc.queryForObject("SELECT member_category_id FROM members WHERE id = ?", Long.class, memberId)
                == cadet ? cadetFee : adultFee;
        return charge(memberId, periodId, "MEMBERSHIP", null, concept, "Cuota societaria", "8500");
    }

    /** Un seguro deportivo de $3.000. */
    private long insuranceCharge(long memberId, long periodId) {
        return charge(memberId, periodId, "OTHER", null, insurance, "Seguro deportivo", "3000");
    }

    /** La cuota de actividad del grupo, de $12.000, con su inscripción. */
    private long activity(long memberId, long periodId, long groupId, long conceptId) {
        long enrollment = jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on) "
                + "VALUES (?, ?, DATE '2025-03-01') RETURNING id", Long.class, memberId, groupId);
        return charge(memberId, periodId, "ACTIVITY", enrollment, conceptId, "Cuota de actividad", "12000");
    }

    private long charge(long memberId, long periodId, String type, Long enrollmentId, long conceptId,
                        String description, String amount) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, ?::charge_type, ?, ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, periodId,
                memberId, personOf(memberId), type, enrollmentId, conceptId, description, new BigDecimal(amount),
                account);
    }

    private void markPaid(long chargeId) {
        long method = paymentMethod();
        List<Long> boxes = jdbc.queryForList("SELECT id FROM financial_accounts WHERE code = 'CAJA'", Long.class);
        long box = boxes.isEmpty()
                ? jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                        + "VALUES ('CAJA', 'Caja', 'CASH', ?) RETURNING id", Long.class, account)
                : boxes.get(0);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES ('S-' || lpad(?::text, 6, '0'), ?, ?, ?, "
                + "(SELECT amount FROM charges WHERE id = ?)) RETURNING id", Long.class, chargeId, method, box,
                Date.valueOf(thisMonth.atDay(1)), chargeId);
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id = ?", payment, chargeId);
    }

    private long paymentMethod() {
        List<Long> existing = jdbc.queryForList("SELECT id FROM payment_methods WHERE code = 'CASH'", Long.class);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);
    }

    /** Pone el cargo en un lote de débito del período, con el ítem todavía sin respuesta. */
    private void debit(long chargeId, String batchStatus) {
        long person = jdbc.queryForObject("SELECT billed_to_person_id FROM charges WHERE id = ?", Long.class, chargeId);
        long periodId = jdbc.queryForObject("SELECT billing_period_id FROM charges WHERE id = ?", Long.class, chargeId);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, ?, DATE '2025-01-01') RETURNING id", Long.class, person, paymentMethod(),
                "011000000000000000" + String.format("%04d", chargeId));
        long batch = jdbc.queryForObject("INSERT INTO debit_batches (billing_period_id, status, presented_on) "
                + "VALUES (?, ?::debit_batch_status, ?) RETURNING id", Long.class, periodId, batchStatus,
                "DRAFT".equals(batchStatus) ? null : Date.valueOf(thisMonth.atDay(5)));
        long item = jdbc.queryForObject("INSERT INTO debit_batch_items (debit_batch_id, debit_mandate_id, reference, "
                + "amount, result) VALUES (?, ?, ?, 8500, 'PENDING') RETURNING id", Long.class, batch, mandate,
                "REF-" + chargeId);
        jdbc.update("INSERT INTO debit_batch_item_charges (debit_batch_item_id, charge_id) VALUES (?, ?)", item, chargeId);
    }
}
