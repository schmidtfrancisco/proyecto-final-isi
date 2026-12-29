package ar.org.centroblancoynegro.gestion.evaluacion.us100;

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
import java.time.ZoneId;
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
 * Tests ocultos de la US-100 · Cambiar la tarifa de una inscripción.
 *
 * Son de caja negra: la inscripción, las tarifas y los cargos se cargan con SQL
 * directo, el cambio se pide por HTTP y después se mira la base para confirmar
 * qué quedó guardado.
 *
 * Datos base: la categoría Cadete; la disciplina Natación con los grupos
 * Escuela juvenil y Pre-competitivo; en Escuela juvenil, la tarifa general
 * (por defecto), la de Cadete, «Beca 50 %» y «Hermanos», todas con precio; en
 * Pre-competitivo, su general; el socio Rodrigo Sosa Bianchi (N° 1078), Cadete.
 *
 * El aviso de lo ya emitido, el aviso de tarifa sin precio, qué ofrece el
 * selector y que la acción no se muestre en una inscripción cerrada o a otros
 * roles van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-100 · Cambiar la tarifa de una inscripción")
class US100CambiarTarifaDeUnaInscripcionTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long cadete;

    long juvenile;

    long precompetitive;

    long juvenileGeneral;

    long juvenileCadete;

    long scholarship;

    long siblings;

    long precompetitiveGeneral;

    long sosa;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (precios, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, members, member_categories, disciplines, "
                + "discipline_groups, enrollments, accounts, billable_concepts, concept_prices, billing_periods, "
                + "charges RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        cadete = jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES ('Cadete', true) "
                + "RETURNING id", Long.class);
        long swimming = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Natación', 'tabler:swimming', '#1D4ED8', true) RETURNING id", Long.class);
        juvenile = group(swimming, "Escuela juvenil");
        precompetitive = group(swimming, "Pre-competitivo");

        juvenileGeneral = concept(juvenile, null, null, true, true, "20000.00");
        juvenileCadete = concept(juvenile, cadete, "Cadete", false, true, "15000.00");
        scholarship = concept(juvenile, null, "Beca 50 %", false, true, "10000.00");
        siblings = concept(juvenile, null, "Hermanos", false, true, "17000.00");
        precompetitiveGeneral = concept(precompetitive, null, null, true, true, "25000.00");

        sosa = member("Rodrigo", "Sosa Bianchi", 1078);
    }

    // ------------------------------------------------------------------
    //  Cambio de tarifa
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cambio de tarifa: una inscripción sin tarifa fija queda con la elegida, y la respuesta es la inscripción con esa tarifa")
    void cambioDeTarifa() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, null);

        HttpResponse<String> response = change(staff, enrollment, scholarship);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(enrollment);
        assertThat(((Number) JsonPath.read(response.body(), "$.concept.id")).longValue()).isEqualTo(scholarship);
        assertThat((String) JsonPath.read(response.body(), "$.concept.name")).isEqualTo("Beca 50 %");
        assertThat(((Number) JsonPath.read(response.body(), "$.member.id")).longValue()).isEqualTo(sosa);
        assertThat(((Number) JsonPath.read(response.body(), "$.group.id")).longValue()).isEqualTo(juvenile);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
    }

    @Test
    @DisplayName("Cambio de tarifa: una inscripción con tarifa fija pasa a la nueva")
    void deUnaTarifaFijaAOtra() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, scholarship);

        HttpResponse<String> response = change(staff, enrollment, siblings);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.concept.id")).longValue()).isEqualTo(siblings);
        assertThat(conceptOf(enrollment)).isEqualTo(siblings);
    }

    @Test
    @DisplayName("Cambio de tarifa: con baja programada también se puede, y la fecha de baja no cambia")
    void conBajaProgramada() {
        LocalDate end = today.plusDays(10);
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), end, null);

        HttpResponse<String> response = change(staff, enrollment, scholarship);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
        assertThat(enrollmentRow(enrollment).get("ended_on").toString()).isEqualTo(end.toString());
    }

    // ------------------------------------------------------------------
    //  Volver a la que corresponde
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Volver a la que corresponde: con conceptId null deja de tener tarifa fija, y la respuesta trae concept null")
    void volverALaQueCorresponde() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, scholarship);

        HttpResponse<String> response = staff.put(url(enrollment), "{\"conceptId\": null}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Object concept = JsonPath.read(response.body(), "$.concept");
        assertThat(concept).isNull();
        assertThat(enrollmentRow(enrollment).get("concept_id")).isNull();
    }

    // ------------------------------------------------------------------
    //  Los cargos emitidos no cambian
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Los cargos emitidos no cambian: el cargo ya emitido conserva su tarifa, importe y descripción")
    void losCargosEmitidosNoCambian() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, null);
        long charge = activityCharge(enrollment, juvenileCadete, "Natación — Escuela juvenil", "15000.00");

        HttpResponse<String> response = change(staff, enrollment, scholarship);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM charges WHERE id = ?", charge);
        assertThat(((Number) row.get("concept_id")).longValue()).isEqualTo(juvenileCadete);
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("15000.00");
        assertThat(row.get("description")).isEqualTo("Natación — Escuela juvenil");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Inscripción cerrada
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Inscripción cerrada: con baja de hoy o anterior responde ENROLLMENT_ALREADY_ENDED con endedOn y no cambia la tarifa")
    void inscripcionCerrada() {
        for (LocalDate end : new LocalDate[] {today, today.minusMonths(1)}) {
            long enrollment = enroll(sosa, juvenile, today.minusMonths(6), end, scholarship);

            HttpResponse<String> response = change(staff, enrollment, siblings);

            Errors.verify(response, 409, "ENROLLMENT_ALREADY_ENDED");
            assertThat((String) JsonPath.read(response.body(), "$.details.endedOn")).isEqualTo(end.toString());
            assertThat(conceptOf(enrollment)).as("baja %s", end).isEqualTo(scholarship);
            jdbc.update("DELETE FROM enrollments WHERE id = ?", enrollment);
        }
    }

    @Test
    @DisplayName("Inscripción cerrada: tampoco se puede volver a la que corresponde")
    void inscripcionCerradaSinTarifaFija() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(6), today.minusDays(5), scholarship);

        HttpResponse<String> response = staff.put(url(enrollment), "{\"conceptId\": null}");

        Errors.verify(response, 409, "ENROLLMENT_ALREADY_ENDED");
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
    }

    // ------------------------------------------------------------------
    //  Tarifa sin precio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Tarifa sin precio: una tarifa del grupo sin precio vigente se acepta igual")
    void tarifaSinPrecio() {
        long noPrice = concept(juvenile, null, "Promoción verano", false, true, null);
        long futurePrice = concept(juvenile, null, "Promoción otoño", false, true, null);
        price(futurePrice, "8000.00", today.plusMonths(2));
        long first = enroll(sosa, juvenile, today.minusMonths(4), null, null);
        long other = member("Lucía", "Pereyra", 1079);
        long second = enroll(other, juvenile, today.minusMonths(4), null, null);

        HttpResponse<String> withoutPrice = change(staff, first, noPrice);
        HttpResponse<String> notYet = change(staff, second, futurePrice);

        assertThat(withoutPrice.statusCode()).as(withoutPrice.body()).isEqualTo(200);
        assertThat(conceptOf(first)).isEqualTo(noPrice);
        assertThat(notYet.statusCode()).as(notYet.body()).isEqualTo(200);
        assertThat(conceptOf(second)).isEqualTo(futurePrice);
    }

    // ------------------------------------------------------------------
    //  Tarifa de otro grupo o desactivada al confirmar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Tarifa de otro grupo: una de otro grupo, una de cuota social o una inexistente responde VALIDATION_ERROR en conceptId")
    void tarifaDeOtroGrupo() {
        long membership = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, name, "
                + "is_default, is_active) VALUES ('MEMBERSHIP', ?, 'Cuota Cadete', true, true) RETURNING id",
                Long.class, cadete);
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, scholarship);

        for (long concept : new long[] {precompetitiveGeneral, membership, 9999}) {
            HttpResponse<String> response = change(staff, enrollment, concept);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as("concepto %d", concept).contains("conceptId");
        }
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
    }

    @Test
    @DisplayName("Tarifa desactivada al confirmar: una tarifa del grupo desactivada responde CONCEPT_INACTIVE y no cambia la tarifa")
    void tarifaDesactivada() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, scholarship);
        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", siblings);

        HttpResponse<String> response = change(staff, enrollment, siblings);

        Errors.verify(response, 409, "CONCEPT_INACTIVE");
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría y administrador: el contador no puede cambiar la tarifa, el administrador sí")
    void soloSecretariaYAdministrador() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(change(loggedIn("contador@gmail.com"), enrollment, scholarship), 403, "FORBIDDEN");
        assertThat(enrollmentRow(enrollment).get("concept_id")).isNull();

        HttpResponse<String> admin = change(loggedIn("admin@gmail.com"), enrollment, scholarship);
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(conceptOf(enrollment)).isEqualTo(scholarship);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Inscripción inexistente: responde 404 ENROLLMENT_NOT_FOUND")
    void inscripcionInexistente() {
        Errors.verify(change(staff, 9999, scholarship), 404, "ENROLLMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cambia nada")
    void sinSesion() {
        long enrollment = enroll(sosa, juvenile, today.minusMonths(4), null, null);

        Errors.verify(change(new Client(port), enrollment, scholarship), 401, "UNAUTHENTICATED");
        assertThat(enrollmentRow(enrollment).get("concept_id")).isNull();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long enrollment) {
        return "/api/enrollments/" + enrollment + "/concept";
    }

    private static HttpResponse<String> change(Client client, long enrollment, long concept) {
        return client.put(url(enrollment), "{\"conceptId\": " + concept + "}");
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private Map<String, Object> enrollmentRow(long id) {
        return jdbc.queryForMap("SELECT * FROM enrollments WHERE id = ?", id);
    }

    /** La tarifa fija guardada; falla si quedó vacía. */
    private long conceptOf(long enrollment) {
        Object concept = enrollmentRow(enrollment).get("concept_id");
        assertThat(concept).as("concept_id de la inscripción %d", enrollment).isNotNull();
        return ((Number) concept).longValue();
    }

    private long group(long discipline, String name) {
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active) VALUES (?, ?, true) "
                + "RETURNING id", Long.class, discipline, name);
    }

    private long member(String firstName, String lastName, int number) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, firstName, lastName, Date.valueOf(LocalDate.of(2012, 5, 20)));
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, ?, ?, 'ACTIVE', ?) RETURNING id", Long.class, person, number, cadete,
                Date.valueOf(LocalDate.of(2020, 3, 1)));
    }

    private long enroll(long member, long group, LocalDate enrolledOn, LocalDate endedOn, Long concept) {
        Date ended = null;
        if (endedOn != null) {
            ended = Date.valueOf(endedOn);
        }
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on, "
                + "concept_id) VALUES (?, ?, ?, ?, ?) RETURNING id", Long.class, member, group,
                Date.valueOf(enrolledOn), ended, concept);
    }

    /** Una tarifa de actividad del grupo; con {@code amount} null queda sin precio. */
    private long concept(long group, Long category, String name, boolean isDefault, boolean active, String amount) {
        long id = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, "
                + "member_category_id, name, is_default, is_active) VALUES ('ACTIVITY', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, group, category, name, isDefault, active);
        if (amount != null) {
            price(id, amount, today.minusMonths(6));
        }
        return id;
    }

    private void price(long concept, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                concept, new BigDecimal(amount), Date.valueOf(validFrom));
    }

    /** Un cargo de actividad pendiente del mes actual, ya emitido para la inscripción. */
    private long activityCharge(long enrollment, long concept, String description, String amount) {
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.2.01.001', 'Natación', 'INCOME', true, true) RETURNING id", Long.class);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, today.getYear(), today.getMonthValue(),
                Date.valueOf(today.withDayOfMonth(10)));
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, sosa);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'ACTIVITY', ?, ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period, sosa,
                person, enrollment, concept, description, new BigDecimal(amount), account);
    }
}
