package ar.org.centroblancoynegro.gestion.evaluacion.us1;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-1 · Registrar el alta de un socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Fecha de alta por defecto" (lo que propone
 * la pantalla), "Solo categorías activas a la vista", "Número no numérico" y
 * "Nombre de grupo sugerido" son de la pantalla y van en la lista de verificación.
 *
 * Las fechas se calculan con el día de hoy en la zona del club, igual que la app.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-1 · Registrar el alta de un socio")
class US1RegistrarAltaDeSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    /** Restricción temporal para que falle el vínculo con el responsable (test de atomicidad). */
    private static final String BLOCKING_CONSTRAINT = "evaluacion_bloquea_responsable";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;
    LocalDate adultBirth;
    LocalDate minorBirth;

    /** Cuenta del plan de ingreso, imputable y activa (la del concepto de inscripción). */
    long incomeAccount;

    /** Categoría activa que no cobra inscripción. */
    long plainCategory;

    /** Categoría activa que cobra inscripción. */
    long enrollmentCategory;

    @BeforeEach
    void setUpDatabase() {
        jdbc.execute("ALTER TABLE member_guardians DROP CONSTRAINT IF EXISTS " + BLOCKING_CONSTRAINT);
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (socios, responsables, profesores, terceros, conceptos, cargos, configuración, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "family_groups, billing_periods RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Club de prueba') "
                + "ON CONFLICT (id) DO UPDATE SET enrollment_concept_id = NULL");

        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        today = LocalDate.now(CLUB_ZONE);
        adultBirth = today.minusYears(30);
        minorBirth = today.minusYears(10);

        incomeAccount = createPlanAccount("4.1.1.01.001", "Inscripciones", true);
        plainCategory = createCategory("Activo mayor", false, true);
        enrollmentCategory = createCategory("Cadete", true, true);
    }

    @AfterEach
    void removeBlockingConstraint() {
        jdbc.execute("ALTER TABLE member_guardians DROP CONSTRAINT IF EXISTS " + BLOCKING_CONSTRAINT);
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: el socio queda activo, con la fecha de alta y el número indicados")
    void altaValida() {
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, "jp@correo.com"),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/members/" + id));
        assertThat(((Number) JsonPath.read(response.body(), "$.memberNumber")).intValue()).isEqualTo(1500);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("ACTIVE");
        assertThat((String) JsonPath.read(response.body(), "$.joinedOn")).isEqualTo(today.toString());

        Map<String, Object> member = memberRow(id);
        assertThat(member.get("status")).isEqualTo("ACTIVE");
        assertThat(member.get("joined_on").toString()).isEqualTo(today.toString());
        assertThat(((Number) member.get("member_number")).intValue()).isEqualTo(1500);
        assertThat(((Number) member.get("member_category_id")).longValue()).isEqualTo(plainCategory);
        assertThat(member.get("left_on")).isNull();

        assertThat(personCount()).isEqualTo(peopleBefore + 1);
        Map<String, Object> person = personRow(((Number) member.get("person_id")).longValue());
        assertThat(person.get("first_name")).isEqualTo("Juan Pablo");
        assertThat(person.get("last_name")).isEqualTo("Pérez");
        assertThat(person.get("document_number")).isEqualTo("30111222");
        assertThat(person.get("birth_date").toString()).isEqualTo(adultBirth.toString());
        assertThat(person.get("email")).isEqualTo("jp@correo.com");
    }

    @Test
    @DisplayName("Fecha de alta por defecto: se acepta una fecha de alta anterior a hoy")
    void fechaDeAltaPasada() {
        LocalDate past = today.minusDays(40);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, past, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(memberRow(id).get("joined_on").toString()).isEqualTo(past.toString());
    }

    @Test
    @DisplayName("Datos mínimos: sin nombre, apellido, documento ni fecha de nacimiento se rechaza y se señalan")
    void datosMinimos() {
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("  ", "", "", null, null),
                plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("person.firstName", "person.lastName",
                "person.documentNumber", "person.birthDate");
        assertThat(memberCount()).isZero();
        assertThat(personCount()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Persona existente: se reutiliza la persona (un profesor) y no se duplica")
    void personaExistente() {
        long person = createPerson("Gabriela Noemí", "Bianchi", "31204660", adultBirth);
        jdbc.update("INSERT INTO teachers (person_id) VALUES (?)", person);
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                existingPerson(person), plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) memberRow(id).get("person_id")).longValue()).isEqualTo(person);
        assertThat(personCount()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Completar datos de una persona existente: se guardan los que faltaban y no se pisan los que tenía")
    void completarDatosDeUnaPersonaExistente() {
        long person = createPerson("Ramón Alberto", "Ferreyra", null, null);
        jdbc.update("INSERT INTO third_parties (legal_name, person_id) VALUES ('Ferreyra Fletes', ?)", person);

        HttpResponse<String> response = staff.post("/api/members", request(
                "\"personId\": " + person + ", \"person\": "
                        + personJson("Otro nombre", "Otro apellido", "22333444", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> row = personRow(person);
        assertThat(row.get("document_number")).isEqualTo("22333444");
        assertThat(row.get("birth_date").toString()).isEqualTo(adultBirth.toString());
        assertThat(row.get("first_name")).isEqualTo("Ramón Alberto");
        assertThat(row.get("last_name")).isEqualTo("Ferreyra");
    }

    @Test
    @DisplayName("Completar datos de una persona existente: si sigue faltando la fecha de nacimiento, se rechaza")
    void personaExistenteSinDatos() {
        long person = createPerson("Ramón Alberto", "Ferreyra", "22333444", null);

        HttpResponse<String> response = staff.post("/api/members", request(
                existingPerson(person), plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("person.birthDate");
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Persona ya socia: se rechaza e informa el socio")
    void personaYaSocia() {
        long person = createPerson("Marcelo Fabián", "Sosa", "24905771", adultBirth);
        createMember(person, plainCategory, 1156, true);

        HttpResponse<String> response = staff.post("/api/members", request(
                existingPerson(person), plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "PERSON_ALREADY_MEMBER");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.member.memberNumber")).intValue())
                .isEqualTo(1156);
        assertThat((String) JsonPath.read(response.body(), "$.details.member.status")).isEqualTo("ACTIVE");
        assertThat(memberCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Persona ya socia: también si está dada de baja")
    void personaYaSociaDadaDeBaja() {
        long person = createPerson("Héctor Raúl", "Gauna", "14552019", adultBirth);
        createMember(person, plainCategory, 412, false);

        HttpResponse<String> response = staff.post("/api/members", request(
                existingPerson(person), plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "PERSON_ALREADY_MEMBER");
        assertThat((String) JsonPath.read(response.body(), "$.details.member.status")).isEqualTo("INACTIVE");
        assertThat(memberCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Categoría desactivada mientras cargo: se rechaza")
    void categoriaDesactivada() {
        long inactive = createCategory("Adherente", false, false);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                inactive, today, 1500, "null", "null"));

        Errors.verify(response, 409, "CATEGORY_INACTIVE");
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Fecha de alta futura: se rechaza")
    void fechaDeAltaFutura() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today.plusDays(1), 1500, "null", "null"));

        Errors.verify(response, 400, "FUTURE_JOIN_DATE");
        assertThat(memberCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Inscripción y cuota
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Inscripción según la categoría: el cargo va a nombre del responsable primario del menor")
    void inscripcionDeUnMenor() {
        long concept = configureEnrollment("4500.00", true, true);
        long period = openCurrentPeriod();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                enrollmentCategory, today, 1848,
                newGuardian("Gabriela Noemí", "Bianchi", "31204660", "gabi@correo.com", "351 602-7734"),
                "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        long guardian = jdbc.queryForObject(
                "SELECT guardian_person_id FROM member_guardians WHERE member_id = ?", Long.class, id);

        List<Map<String, Object>> charges = chargesOf(id);
        assertThat(charges).hasSize(1);
        Map<String, Object> charge = charges.get(0);
        assertThat(charge.get("charge_type")).isEqualTo("OTHER");
        assertThat(((Number) charge.get("concept_id")).longValue()).isEqualTo(concept);
        assertThat((BigDecimal) charge.get("amount")).isEqualByComparingTo("4500");
        assertThat(((Number) charge.get("income_account_id")).longValue()).isEqualTo(incomeAccount);
        assertThat(((Number) charge.get("billed_to_person_id")).longValue()).isEqualTo(guardian);
        assertThat(((Number) charge.get("billing_period_id")).longValue()).isEqualTo(period);
        assertThat(charge.get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Inscripción según la categoría: a un socio mayor el cargo le sale a su nombre")
    void inscripcionDeUnMayor() {
        configureEnrollment("4500.00", true, true);
        openCurrentPeriod();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        long person = ((Number) memberRow(id).get("person_id")).longValue();
        List<Map<String, Object>> charges = chargesOf(id);
        assertThat(charges).hasSize(1);
        assertThat(((Number) charges.get(0).get("billed_to_person_id")).longValue()).isEqualTo(person);
    }

    @Test
    @DisplayName("Sin inscripción: una categoría que no la cobra no genera ningún cargo")
    void sinInscripcion() {
        configureEnrollment("4500.00", true, true);
        openCurrentPeriod();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(chargesOf(id)).isEmpty();
    }

    @Test
    @DisplayName("Sin cuota automática: aunque la categoría tenga precio, no se emite la cuota societaria")
    void sinCuotaAutomatica() {
        configureEnrollment("4500.00", true, true);
        openCurrentPeriod();
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                + "SELECT id, 8500, DATE '2020-01-01' FROM billable_concepts "
                + "WHERE member_category_id = ? AND is_default", enrollmentCategory);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        List<Map<String, Object>> charges = chargesOf(id);
        assertThat(charges).extracting(c -> c.get("charge_type")).containsExactly("OTHER");
    }

    @Test
    @DisplayName("Sin período abierto: si no existe el período del mes, se rechaza el alta e informa cuál")
    void sinPeriodoAbierto() {
        configureEnrollment("4500.00", true, true);
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "NO_OPEN_PERIOD");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue())
                .isEqualTo(today.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(today.getMonthValue());
        assertThat(memberCount()).isZero();
        assertThat(personCount()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Sin período abierto: también si el período del mes ya fue generado")
    void periodoDelMesYaGenerado() {
        configureEnrollment("4500.00", true, true);
        long period = openCurrentPeriod();
        jdbc.update("UPDATE billing_periods SET status = 'GENERATED', generated_at = now() WHERE id = ?", period);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "NO_OPEN_PERIOD");
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Sin período abierto: si la categoría no cobra inscripción, el alta se hace igual")
    void sinPeriodoNiInscripcion() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @ParameterizedTest(name = "Inscripción no configurada: {0}")
    @ValueSource(strings = {"NOT_SET", "INACTIVE", "NO_ACCOUNT", "NO_PRICE"})
    void inscripcionNoConfigurada(String reason) {
        openCurrentPeriod();
        switch (reason) {
            case "INACTIVE" -> configureEnrollment("4500.00", false, true);
            case "NO_ACCOUNT" -> configureEnrollment("4500.00", true, false);
            case "NO_PRICE" -> {
                long concept = configureEnrollment(null, true, true);
                // Un precio que todavía no rige: no hay precio vigente.
                jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                        + "VALUES (?, 4500, DATE '2099-01-01')", concept);
            }
            default -> { } // NOT_SET: la configuración no tiene concepto de inscripción
        }

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "ENROLLMENT_NOT_CONFIGURED");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Inscripción sin costo: con precio cero el socio se crea y no se genera el cargo")
    void inscripcionSinCosto() {
        configureEnrollment("0.00", true, true);
        openCurrentPeriod();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                enrollmentCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(chargesOf(id)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Número de socio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Número sugerido: el siguiente al más alto, contando los dados de baja")
    void numeroSugerido() {
        createMember(createPerson("Ana", "Uno", "10000001", adultBirth), plainCategory, 15, true);
        createMember(createPerson("Beto", "Dos", "10000002", adultBirth), plainCategory, 120, false);
        createMember(createPerson("Carla", "Tres", "10000003", adultBirth), plainCategory, 7, true);

        HttpResponse<String> response = staff.get("/api/members/next-number");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.memberNumber")).intValue()).isEqualTo(121);
    }

    @Test
    @DisplayName("Número editable: se guarda el número escrito, aunque no sea el sugerido")
    void numeroEditable() {
        createMember(createPerson("Ana", "Uno", "10000001", adultBirth), plainCategory, 15, true);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 5000, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) memberRow(id).get("member_number")).intValue()).isEqualTo(5000);
    }

    @Test
    @DisplayName("Número repetido: se rechaza aunque el socio que lo tiene esté dado de baja")
    void numeroRepetido() {
        createMember(createPerson("Beto", "Dos", "10000002", adultBirth), plainCategory, 77, false);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 77, "null", "null"));

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly("memberNumber");
        assertThat(memberCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Número obligatorio: sin número se rechaza y se señala el campo")
    void numeroObligatorio() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, null, "null", "null"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("memberNumber");
        assertThat(memberCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Responsables
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Menor sin responsable: se rechaza")
    void menorSinResponsable() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848, "null", "null"));

        Errors.verify(response, 400, "GUARDIAN_REQUIRED");
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Responsable nuevo o existente: se puede elegir una persona ya registrada")
    void responsableExistente() {
        long guardian = createPerson("Carlos Alberto", "Bianchi", "12884031", today.minusYears(68));
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848, existingGuardian(guardian, "Abuelo"), "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(guardiansOf(id)).extracting(g -> ((Number) g.get("guardian_person_id")).longValue())
                .containsExactly(guardian);
        assertThat(personCount()).isEqualTo(peopleBefore + 1);
    }

    @Test
    @DisplayName("Responsable nuevo o existente: se puede crear la persona responsable en el mismo alta")
    void responsableNuevo() {
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848,
                newGuardian("Gabriela Noemí", "Bianchi", "31204660", "gabi@correo.com", "351 602-7734"),
                "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(personCount()).isEqualTo(peopleBefore + 2);
        long guardian = ((Number) guardiansOf(id).get(0).get("guardian_person_id")).longValue();
        Map<String, Object> person = personRow(guardian);
        assertThat(person.get("document_number")).isEqualTo("31204660");
        assertThat(person.get("email")).isEqualTo("gabi@correo.com");
        assertThat(person.get("phone")).isEqualTo("351 602-7734");
    }

    @Test
    @DisplayName("Datos de contacto obligatorios: un responsable nuevo sin teléfono ni mail se rechaza")
    void datosDeContactoObligatorios() {
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848,
                newGuardian("Gabriela Noemí", "Bianchi", "31204660", null, null), "null"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("guardian.person.email", "guardian.person.phone");
        assertThat(memberCount()).isZero();
        assertThat(personCount()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Menor con responsable: queda vinculado como responsable principal, con su vínculo")
    void menorConResponsable() {
        long guardian = createPerson("Gabriela Noemí", "Bianchi", "31204660", adultBirth);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848, existingGuardian(guardian, "Madre"), "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        List<Map<String, Object>> guardians = guardiansOf(id);
        assertThat(guardians).hasSize(1);
        assertThat(guardians.get(0).get("is_primary")).isEqualTo(true);
        assertThat(guardians.get(0).get("relationship")).isEqualTo("Madre");
    }

    // ------------------------------------------------------------------
    //  Grupo familiar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sugerencia por responsable: se sugieren los grupos de los socios de los que ya es responsable")
    void sugerenciaPorResponsable() {
        long guardian = createPerson("Gabriela Noemí", "Bianchi", "31204660", adultBirth);
        long sosaBianchi = createGroup("Sosa Bianchi", true);
        long bianchi = createGroup("Bianchi", true);
        long other = createGroup("Pérez", true);
        long lucia = createMember(createPerson("Lucía Belén", "Sosa Bianchi", "50111222", minorBirth),
                plainCategory, 1078, true);
        long tomas = createMember(createPerson("Tomás", "Bianchi", "50111333", minorBirth),
                plainCategory, 1411, true);
        long juan = createMember(createPerson("Juan", "Pérez", "50111444", minorBirth),
                plainCategory, 1500, true);
        setGroup(lucia, sosaBianchi);
        setGroup(tomas, bianchi);
        setGroup(juan, other);
        linkGuardian(lucia, guardian);
        linkGuardian(tomas, guardian);

        HttpResponse<String> response = staff.get("/api/family-groups?guardianPersonId=" + guardian);

        assertThat(response.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(response.body(), "$[*].id");
        assertThat(ids).extracting(Number::longValue).containsExactlyInAnyOrder(sosaBianchi, bianchi);
    }

    @Test
    @DisplayName("Información de cada grupo: el buscador trae los socios que lo forman, por grupo o por integrante")
    void informacionDeCadaGrupo() {
        long sosa = createGroup("Sosa", true);
        createGroup("Sosa viejo", false);
        long marcelo = createMember(createPerson("Marcelo Fabián", "Sosa", "24905771", adultBirth),
                plainCategory, 1156, true);
        long julieta = createMember(createPerson("Julieta", "Sosa", "45111222", adultBirth),
                plainCategory, 1290, true);
        setGroup(marcelo, sosa);
        setGroup(julieta, sosa);

        HttpResponse<String> byName = staff.get("/api/family-groups?search=Sosa");

        assertThat(byName.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(byName.body(), "$[*].id");
        assertThat(ids).extracting(Number::longValue).containsExactly(sosa);
        List<String> firstNames = JsonPath.read(byName.body(), "$[0].members[*].firstName");
        assertThat(firstNames).containsExactlyInAnyOrder("Marcelo Fabián", "Julieta");
        List<Number> numbers = JsonPath.read(byName.body(), "$[0].members[*].memberNumber");
        assertThat(numbers).extracting(Number::intValue).containsExactlyInAnyOrder(1156, 1290);

        HttpResponse<String> byMember = staff.get("/api/family-groups?search=Julieta");

        List<Number> found = JsonPath.read(byMember.body(), "$[*].id");
        assertThat(found).extracting(Number::longValue).containsExactly(sosa);
    }

    @Test
    @DisplayName("Crear el grupo desde el alta: el grupo queda creado, activo, con el socio asignado")
    void crearElGrupoDesdeElAlta() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "{ \"id\": null, \"name\": \"Familia Pérez\" }"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Number groupId = (Number) memberRow(id).get("family_group_id");
        assertThat(groupId).isNotNull();
        Map<String, Object> group = jdbc.queryForMap("SELECT name, is_active FROM family_groups WHERE id = ?",
                groupId.longValue());
        assertThat(group.get("name")).isEqualTo("Familia Pérez");
        assertThat(group.get("is_active")).isEqualTo(true);
        assertThat((String) JsonPath.read(response.body(), "$.familyGroup.name")).isEqualTo("Familia Pérez");
    }

    @Test
    @DisplayName("Grupo opcional: sin grupo el socio se crea sin grupo")
    void grupoOpcional() {
        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(memberRow(id).get("family_group_id")).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Elegir otro grupo: se guarda el grupo existente que se eligió")
    void elegirOtroGrupo() {
        long group = createGroup("Bianchi Ferreyra", true);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "{ \"id\": " + group + ", \"name\": null }"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) memberRow(id).get("family_group_id")).longValue()).isEqualTo(group);
    }

    // ------------------------------------------------------------------
    //  Nueva persona
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Documento duplicado: se rechaza e informa la persona que lo tiene")
    void documentoDuplicado() {
        long existing = createPerson("Gabriela Noemí", "Bianchi", "31204660", adultBirth);
        int peopleBefore = personCount();

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "31204660", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "DUPLICATE_DOCUMENT");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("person.documentNumber");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.person.id")).longValue()).isEqualTo(existing);
        assertThat((Object) JsonPath.read(response.body(), "$.details.person.member")).isNull();
        assertThat(personCount()).isEqualTo(peopleBefore);
        assertThat(memberCount()).isZero();
    }

    @Test
    @DisplayName("Documento duplicado: si la persona es socia, se informa su número de socio")
    void documentoDuplicadoDeUnSocio() {
        long existing = createPerson("María Elena", "Gauna", "24905771", adultBirth);
        createMember(existing, plainCategory, 204, true);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "24905771", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));

        Errors.verify(response, 409, "DUPLICATE_DOCUMENT");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.person.member.memberNumber")).intValue())
                .isEqualTo(204);
    }

    @Test
    @DisplayName("Posible duplicado por mail: un mail que ya tiene otra persona no bloquea el alta")
    void mailDuplicadoNoBloquea() {
        long existing = createPerson("Laura", "Fernández", "28111222", adultBirth);
        jdbc.update("UPDATE people SET email = 'laura.f@correo.com' WHERE id = ?", existing);

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, "Laura.F@correo.com"),
                plainCategory, today, 1500, "null", "null"));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(memberCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Otros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Atomicidad: si falla el vínculo con el responsable, no queda creada la persona, el socio, el responsable ni el grupo")
    void atomicidad() {
        int peopleBefore = personCount();
        // Hace que la base rechace cualquier vínculo nuevo. NOT VALID: no revisa las filas existentes.
        jdbc.execute("ALTER TABLE member_guardians ADD CONSTRAINT " + BLOCKING_CONSTRAINT
                + " CHECK (false) NOT VALID");

        HttpResponse<String> response = staff.post("/api/members", request(
                newPerson("Rodrigo Emanuel", "Sosa Bianchi", "48312905", minorBirth, null),
                plainCategory, today, 1848,
                newGuardian("Gabriela Noemí", "Bianchi", "31204660", "gabi@correo.com", "351 602-7734"),
                "{ \"id\": null, \"name\": \"Familia Sosa Bianchi\" }"));

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(memberCount()).isZero();
        assertThat(personCount()).isEqualTo(peopleBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isZero();
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede dar el alta; el administrador sí")
    void soloSecretariaYAdministrador() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "null")), 403, "FORBIDDEN");
        assertThat(memberCount()).isZero();

        HttpResponse<String> response = loggedIn("admin@gmail.com").post("/api/members", request(
                newPerson("Juan Pablo", "Pérez", "30111222", adultBirth, null),
                plainCategory, today, 1500, "null", "null"));
        assertThat(response.statusCode()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: el número sugerido responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get("/api/members/next-number"), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("Buscador de personas: por apellido o documento, ordenado, con lo que es cada persona")
    void buscadorDePersonas() {
        long gabriela = createPerson("Gabriela Noemí", "Bianchi", "31204660", adultBirth);
        long carlos = createPerson("Carlos Alberto", "Bianchi", "12884031", today.minusYears(68));
        long tomas = createPerson("Tomás", "Bianchi Ferreyra", "47106552", today.minusYears(19));
        createPerson("Juan Pablo", "Pérez", "30111222", adultBirth);
        jdbc.update("INSERT INTO teachers (person_id) VALUES (?)", gabriela);
        createMember(carlos, plainCategory, 377, true);
        long thirdParty = jdbc.queryForObject(
                "INSERT INTO third_parties (legal_name, person_id) VALUES ('Fletes Tomás', ?) RETURNING id",
                Long.class, tomas);

        HttpResponse<String> response = staff.get("/api/people/search?q=Bianchi");

        assertThat(response.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(response.body(), "$[*].id");
        assertThat(ids).extracting(Number::longValue).containsExactly(carlos, gabriela, tomas);
        assertThat((Boolean) JsonPath.read(response.body(), "$[1].isTeacher")).isTrue();
        assertThat((Boolean) JsonPath.read(response.body(), "$[0].isTeacher")).isFalse();
        assertThat(((Number) JsonPath.read(response.body(), "$[0].member.memberNumber")).intValue()).isEqualTo(377);
        assertThat((Object) JsonPath.read(response.body(), "$[1].member")).isNull();
        assertThat(((Number) JsonPath.read(response.body(), "$[2].thirdParty.id")).longValue()).isEqualTo(thirdParty);
        assertThat((String) JsonPath.read(response.body(), "$[2].thirdParty.legalName")).isEqualTo("Fletes Tomás");
        assertThat((Object) JsonPath.read(response.body(), "$[0].thirdParty")).isNull();

        HttpResponse<String> byDocument = staff.get("/api/people/search?q=31204660");

        List<Number> found = JsonPath.read(byDocument.body(), "$[*].id");
        assertThat(found).extracting(Number::longValue).containsExactly(gabriela);
    }

    @Test
    @DisplayName("Buscador por mail: coincidencia exacta sin importar mayúsculas")
    void buscadorPorMail() {
        long laura = createPerson("Laura", "Fernández", "28111222", adultBirth);
        jdbc.update("UPDATE people SET email = 'laura.f@correo.com' WHERE id = ?", laura);

        HttpResponse<String> exact = staff.get("/api/people/search?email=Laura.F@correo.com");

        assertThat(exact.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(exact.body(), "$[*].id");
        assertThat(ids).extracting(Number::longValue).containsExactly(laura);

        HttpResponse<String> partial = staff.get("/api/people/search?email=laura");
        List<Number> none = JsonPath.read(partial.body(), "$[*].id");
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("Precio de la inscripción: devuelve el precio vigente del concepto configurado")
    void precioDeInscripcion() {
        long concept = configureEnrollment("4500.00", true, true);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                + "VALUES (?, 9999, DATE '2099-01-01')", concept);

        HttpResponse<String> response = staff.get("/api/members/enrollment-fee");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.amount").toString()))
                .isEqualByComparingTo("4500");
    }

    @Test
    @DisplayName("Precio de la inscripción: sin concepto configurado responde el mismo error que el alta")
    void precioDeInscripcionNoConfigurado() {
        HttpResponse<String> response = staff.get("/api/members/enrollment-fee");

        Errors.verify(response, 409, "ENROLLMENT_NOT_CONFIGURED");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("NOT_SET");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia: armado del pedido
    // ------------------------------------------------------------------

    private String request(String personPart, long categoryId, LocalDate joinedOn, Integer memberNumber,
            String guardian, String familyGroup) {
        return """
                { %s,
                  "categoryId": %d, "joinedOn": "%s", "memberNumber": %s,
                  "guardian": %s, "familyGroup": %s }
                """.formatted(personPart, categoryId, joinedOn, memberNumber, guardian, familyGroup);
    }

    private String newPerson(String firstName, String lastName, String document, LocalDate birth, String email) {
        return "\"personId\": null, \"person\": " + personJson(firstName, lastName, document, birth, email);
    }

    private String existingPerson(long personId) {
        return "\"personId\": " + personId + ", \"person\": null";
    }

    private String personJson(String firstName, String lastName, String document, LocalDate birth, String email) {
        return """
                { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                  "birthDate": %s, "email": %s, "phone": null, "address": null }
                """.formatted(json(firstName), json(lastName), json(document), json(birth), json(email));
    }

    private String newGuardian(String firstName, String lastName, String document, String email, String phone) {
        return """
                { "personId": null,
                  "person": { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                              "birthDate": "%s", "email": %s, "phone": %s },
                  "relationship": "Madre" }
                """.formatted(json(firstName), json(lastName), json(document), adultBirth, json(email), json(phone));
    }

    private String existingGuardian(long personId, String relationship) {
        return "{ \"personId\": " + personId + ", \"person\": null, \"relationship\": " + json(relationship) + " }";
    }

    private static String json(Object value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia: datos con SQL directo
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createPlanAccount(String numberCode, String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, 'INCOME', true, ?) RETURNING id",
                Long.class, numberCode, name, active);
    }

    /** Una categoría con su concepto de cuota por defecto, como la deja la US-12. */
    private long createCategory(String name, boolean chargesEnrollment, boolean active) {
        long id = jdbc.queryForObject(
                "INSERT INTO member_categories (name, charges_enrollment, is_active) VALUES (?, ?, ?) RETURNING id",
                Long.class, name, chargesEnrollment, active);
        jdbc.update("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true)", id);
        return id;
    }

    /**
     * Crea el concepto esporádico de inscripción y lo deja configurado en el club.
     * Con {@code price} nulo no le carga precio. Devuelve el id del concepto.
     */
    private long configureEnrollment(String price, boolean active, boolean withAccount) {
        long concept = jdbc.queryForObject(
                "INSERT INTO billable_concepts (code, name, charge_type, income_account_id, is_active) "
                        + "VALUES ('INS', 'Inscripción', 'OTHER', ?, ?) RETURNING id",
                Long.class, withAccount ? incomeAccount : null, active);
        if (price != null) {
            jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                    + "VALUES (?, CAST(? AS numeric), DATE '2020-01-01')", concept, price);
        }
        jdbc.update("UPDATE club_settings SET enrollment_concept_id = ? WHERE id = 1", concept);
        return concept;
    }

    /** El período de facturación del mes actual, abierto. Devuelve su id. */
    private long openCurrentPeriod() {
        return jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, today.getYear(), today.getMonthValue(), java.sql.Date.valueOf(today.withDayOfMonth(10)));
    }

    private long createPerson(String firstName, String lastName, String document, LocalDate birth) {
        // El tipo de documento queda en DNI, el valor por defecto de la columna.
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_number, birth_date) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, document,
                birth == null ? null : java.sql.Date.valueOf(birth));
    }

    /** Un socio de la persona, activo o dado de baja. Devuelve el id del socio. */
    private long createMember(long personId, long categoryId, int number, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2020-01-01', ?) RETURNING id",
                Long.class, personId, number, categoryId, active ? "ACTIVE" : "INACTIVE",
                active ? null : java.sql.Date.valueOf("2025-06-30"));
    }

    private long createGroup(String name, boolean active) {
        return jdbc.queryForObject("INSERT INTO family_groups (name, is_active) VALUES (?, ?) RETURNING id",
                Long.class, name, active);
    }

    private void setGroup(long memberId, long groupId) {
        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", groupId, memberId);
    }

    private void linkGuardian(long memberId, long guardianPersonId) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                + "VALUES (?, ?, 'Madre', true)", memberId, guardianPersonId);
    }

    private Map<String, Object> memberRow(long id) {
        return jdbc.queryForMap("SELECT person_id, member_number, member_category_id, status::text AS status, "
                + "joined_on, left_on, family_group_id FROM members WHERE id = ?", id);
    }

    private Map<String, Object> personRow(long id) {
        return jdbc.queryForMap("SELECT * FROM people WHERE id = ?", id);
    }

    private List<Map<String, Object>> chargesOf(long memberId) {
        return jdbc.queryForList("SELECT charge_type::text AS charge_type, concept_id, amount, income_account_id, "
                + "billed_to_person_id, billing_period_id, status::text AS status FROM charges WHERE member_id = ?",
                memberId);
    }

    private List<Map<String, Object>> guardiansOf(long memberId) {
        return jdbc.queryForList("SELECT guardian_person_id, relationship, is_primary "
                + "FROM member_guardians WHERE member_id = ?", memberId);
    }

    private int memberCount() {
        return jdbc.queryForObject("SELECT count(*) FROM members", Integer.class);
    }

    private int personCount() {
        return jdbc.queryForObject("SELECT count(*) FROM people", Integer.class);
    }
}
