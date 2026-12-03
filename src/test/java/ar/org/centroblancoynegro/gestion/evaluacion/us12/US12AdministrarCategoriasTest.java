package ar.org.centroblancoynegro.gestion.evaluacion.us12;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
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
 * Tests ocultos de la US-12 · Administrar el catálogo de categorías de socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles", "Manejo de precios",
 * "Solo cuentas activas a la vista" y el aviso de "Rango superpuesto" son de la
 * pantalla y van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-12 · Administrar el catálogo de categorías de socio")
class US12AdministrarCategoriasTest {

    /** Restricción temporal para que falle la creación del concepto (test de atomicidad). */
    private static final String BLOCKING_CONSTRAINT = "evaluacion_bloquea_concepto_cuota";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del administrador ya iniciada. */
    Client admin;

    /** Cuenta del plan de ingreso, imputable y activa. */
    long incomeAccount;

    @BeforeEach
    void setUpDatabase() {
        jdbc.execute("ALTER TABLE billable_concepts DROP CONSTRAINT IF EXISTS " + BLOCKING_CONSTRAINT);
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (categorías, conceptos, precios, socios, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, billing_periods "
                + "RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        admin = loggedIn("admin@gmail.com");
        incomeAccount = createPlanAccount("4.1.1.01.001", "Cuotas sociales", "INCOME", true, true);
    }

    @AfterEach
    void removeBlockingConstraint() {
        jdbc.execute("ALTER TABLE billable_concepts DROP CONSTRAINT IF EXISTS " + BLOCKING_CONSTRAINT);
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos de la categoría: activas e inactivas, con rango, cuenta, socios activos y estado")
    void datosDeLaCategoria() {
        long active = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long inactive = createCategory("ADH", "Adherente", null, null, null, false);
        createMember(active, true);
        createMember(active, true);
        createMember(active, false); // dado de baja: no cuenta

        HttpResponse<String> response = admin.get("/api/member-categories");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> a = findInList(response.body(), active);
        assertThat(a.get("code")).isEqualTo("CAD");
        assertThat(a.get("name")).isEqualTo("Cadete");
        assertThat(((Number) a.get("minAge")).intValue()).isEqualTo(13);
        assertThat(((Number) a.get("maxAge")).intValue()).isEqualTo(17);
        assertThat(a.get("isActive")).isEqualTo(true);
        assertThat(((Number) a.get("membersCount")).intValue()).isEqualTo(2);
        Map<String, Object> account = (Map<String, Object>) a.get("incomeAccount");
        assertThat(((Number) account.get("id")).longValue()).isEqualTo(incomeAccount);
        assertThat(account.get("numberCode")).isEqualTo("4.1.1.01.001");

        Map<String, Object> i = findInList(response.body(), inactive);
        assertThat(i.get("isActive")).isEqualTo(false);
        assertThat(i.get("minAge")).isNull();
        assertThat(i.get("incomeAccount")).isNull();
        assertThat(((Number) i.get("membersCount")).intValue()).isZero();
    }

    @Test
    @DisplayName("Datos de la categoría: el precio vigente es el último que ya empezó a regir")
    void precioVigente() {
        long id = createCategory("ACM", "Activo mayor", 18, 64, incomeAccount, true);
        long concept = defaultConceptOf(id);
        createPrice(concept, "10000.00", "2025-01-01");
        createPrice(concept, "12000.00", "2026-03-01");
        createPrice(concept, "15000.00", "2099-01-01"); // todavía no rige

        HttpResponse<String> response = admin.get("/api/member-categories");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(decimal(findInList(response.body(), id).get("currentPrice"))).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Datos de la categoría: sin precio cargado, el precio vigente viene vacío")
    void sinPrecio() {
        long id = createCategory("VIT", "Vitalicio", 65, null, incomeAccount, true);

        HttpResponse<String> response = admin.get("/api/member-categories");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findInList(response.body(), id).get("currentPrice")).isNull();
    }

    // ------------------------------------------------------------------
    //  Crear una categoría
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Crear una categoría: con todos los datos queda creada y activa")
    void crearUnaCategoria() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": "De 18 a 21 años",
                  "minAge": 18, "maxAge": 21, "incomeAccountId": %d, "chargesEnrollment": true }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/member-categories/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Juvenil");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();

        Map<String, Object> row = categoryRow(id);
        assertThat(row.get("code")).isEqualTo("JUV");
        assertThat(row.get("name")).isEqualTo("Juvenil");
        assertThat(row.get("description")).isEqualTo("De 18 a 21 años");
        assertThat(((Number) row.get("min_age")).intValue()).isEqualTo(18);
        assertThat(((Number) row.get("max_age")).intValue()).isEqualTo(21);
        assertThat(((Number) row.get("income_account_id")).longValue()).isEqualTo(incomeAccount);
        assertThat(row.get("charges_enrollment")).isEqualTo(true);
        assertThat(row.get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Crear una categoría: con solo el nombre se crea igual (el código es opcional)")
    void crearConSoloElNombre() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": null, "name": "Grupo familiar", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(categoryRow(id).get("code")).isNull();
    }

    @Test
    @DisplayName("Datos obligatorios: sin nombre se rechaza y se señala el campo")
    void datosObligatorios() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "   ", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly("name");
        assertThat(categoryCount()).isZero();
    }

    @Test
    @DisplayName("Categoría sin límite de edad: con el rango vacío se crea igual")
    void categoriaSinLimiteDeEdad() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "FAM", "name": "Grupo familiar", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = categoryRow(id);
        assertThat(row.get("min_age")).isNull();
        assertThat(row.get("max_age")).isNull();
    }

    @Test
    @DisplayName("Rango superpuesto: el servidor no lo rechaza, la categoría se crea igual")
    void rangoSuperpuestoNoBloquea() {
        createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 14, "maxAge": 20, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(categoryCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Cuenta de ingreso opcional: sin cuenta se crea igual")
    void cuentaDeIngresoOpcional() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 18, "maxAge": 21, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(categoryRow(id).get("income_account_id")).isNull();
    }

    @Test
    @DisplayName("Se crea su concepto de cuota: queda un concepto de cuota societaria activo y por defecto")
    void seCreaSuConceptoDeCuota() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 18, "maxAge": 21, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        List<Map<String, Object>> concepts = jdbc.queryForList(
                "SELECT charge_type::text AS charge_type, discipline_group_id, is_default, is_active "
                        + "FROM billable_concepts WHERE member_category_id = ?", id);
        assertThat(concepts).hasSize(1);
        assertThat(concepts.get(0).get("charge_type")).isEqualTo("MEMBERSHIP");
        assertThat(concepts.get(0).get("discipline_group_id")).isNull();
        assertThat(concepts.get(0).get("is_default")).isEqualTo(true);
        assertThat(concepts.get(0).get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Atomicidad: si falla la creación del concepto, no queda creada la categoría")
    void atomicidad() {
        // Hace que la base rechace cualquier concepto de cuota nuevo. NOT VALID: no revisa las filas existentes.
        jdbc.execute("ALTER TABLE billable_concepts ADD CONSTRAINT " + BLOCKING_CONSTRAINT
                + " CHECK (charge_type <> 'MEMBERSHIP') NOT VALID");

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 18, "maxAge": 21, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(categoryCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Editar categoría
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar nombre o código: los socios siguen con su categoría y el listado muestra lo nuevo")
    void editarNombreOCodigo() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long member = createMember(id, true);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CDT", "name": "Cadetes", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(memberCategory(member)).isEqualTo(id);
        Map<String, Object> listed = findInList(admin.get("/api/member-categories").body(), id);
        assertThat(listed.get("code")).isEqualTo("CDT");
        assertThat(listed.get("name")).isEqualTo("Cadetes");
    }

    @Test
    @DisplayName("Editar el rango: los socios que ya la tienen no cambian de categoría")
    void editarElRango() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long member = createMember(id, true);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 14, "maxAge": 16, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = categoryRow(id);
        assertThat(((Number) row.get("min_age")).intValue()).isEqualTo(14);
        assertThat(((Number) row.get("max_age")).intValue()).isEqualTo(16);
        assertThat(memberCategory(member)).isEqualTo(id);
    }

    @Test
    @DisplayName("Renombrar no cambia lo emitido: la descripción de los cargos queda igual")
    void renombrarNoCambiaLoEmitido() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long charge = createChargeFor(id, incomeAccount, "Cadete - Marzo 2026");

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadetes", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT description FROM charges WHERE id = ?",
                String.class, charge)).isEqualTo("Cadete - Marzo 2026");
    }

    @Test
    @DisplayName("Cobra inscripción: marcarlo y desmarcarlo se guarda")
    void cobraInscripcion() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);

        HttpResponse<String> on = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": true }
                """.formatted(incomeAccount));
        assertThat(on.statusCode()).isEqualTo(200);
        assertThat(categoryRow(id).get("charges_enrollment")).isEqualTo(true);

        HttpResponse<String> off = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));
        assertThat(off.statusCode()).isEqualTo(200);
        assertThat(categoryRow(id).get("charges_enrollment")).isEqualTo(false);
    }

    @Test
    @DisplayName("Cambiar la cuenta no cambia lo emitido: los cargos siguen en la cuenta anterior")
    void cambiarLaCuentaNoCambiaLoEmitido() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long charge = createChargeFor(id, incomeAccount, "Cadete - Marzo 2026");
        long otherAccount = createPlanAccount("4.1.1.01.002", "Cuotas juveniles", "INCOME", true, true);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(otherAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) categoryRow(id).get("income_account_id")).longValue()).isEqualTo(otherAccount);
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM charges WHERE id = ?",
                Long.class, charge)).isEqualTo(incomeAccount);
    }

    // ------------------------------------------------------------------
    //  Controles al editar o crear
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Código o nombre repetido: un código repetido se rechaza y se señala el campo")
    void codigoRepetido() {
        createCategory("CAD", "Cadete", 13, 17, incomeAccount, false);

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "CAD", "name": "Cadetes nuevos", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("code");
        assertThat(categoryCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Código o nombre repetido: un nombre repetido se rechaza y se señala el campo")
    void nombreRepetido() {
        createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "CDT", "name": "Cadete", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(categoryCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Código o nombre repetido: si se repiten los dos, se señalan los dos")
    void codigoYNombreRepetidos() {
        createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactlyInAnyOrder("code", "name");
    }

    @Test
    @DisplayName("Código o nombre repetido: al editar también se rechaza")
    void repetidoAlEditar() {
        createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long id = createCategory("JUV", "Juvenil", 18, 21, incomeAccount, true);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "JUV", "name": "Cadete", "description": null,
                  "minAge": 18, "maxAge": 21, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(categoryRow(id).get("name")).isEqualTo("Juvenil");
    }

    @Test
    @DisplayName("Rango de edad inválido: al crear con la mínima mayor que la máxima se rechaza")
    void rangoInvalidoAlCrear() {
        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 20, "maxAge": 14, "incomeAccountId": null, "chargesEnrollment": false }
                """);

        Errors.verify(response, 400, "INVALID_AGE_RANGE");
        assertThat(categoryCount()).isZero();
    }

    @Test
    @DisplayName("Rango de edad inválido: al editar también se rechaza y el rango no cambia")
    void rangoInvalidoAlEditar() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 17, "maxAge": 13, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount));

        Errors.verify(response, 400, "INVALID_AGE_RANGE");
        assertThat(((Number) categoryRow(id).get("min_age")).intValue()).isEqualTo(13);
    }

    @ParameterizedTest(name = "Cuenta inválida al confirmar: al crear, {0}")
    @ValueSource(strings = {"INACTIVE", "NOT_POSTABLE", "NOT_INCOME"})
    void cuentaInvalidaAlCrear(String reason) {
        long account = switch (reason) {
            case "INACTIVE" -> createPlanAccount("4.1.1.01.009", "Cuotas viejas", "INCOME", true, false);
            case "NOT_POSTABLE" -> createPlanAccount("4.1.1.00.000", "Cuotas", "INCOME", false, true);
            default -> createPlanAccount("5.1.1.01.001", "Gastos varios", "EXPENSE", true, true);
        };

        HttpResponse<String> response = admin.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": 18, "maxAge": 21, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(account));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(categoryCount()).isZero();
    }

    @Test
    @DisplayName("Cuenta inválida al confirmar: al editar se rechaza y la cuenta no cambia")
    void cuentaInvalidaAlEditar() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        long inactive = createPlanAccount("4.1.1.01.009", "Cuotas viejas", "INCOME", true, false);

        HttpResponse<String> response = admin.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Cadete", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(inactive));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(((Number) categoryRow(id).get("income_account_id")).longValue()).isEqualTo(incomeAccount);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo administrador: la secretaría no puede crear ni editar")
    void soloAdministrador() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        Errors.verify(staff.post("/api/member-categories", """
                { "code": "JUV", "name": "Juvenil", "description": null,
                  "minAge": null, "maxAge": null, "incomeAccountId": null, "chargesEnrollment": false }
                """), 403, "FORBIDDEN");
        Errors.verify(staff.put("/api/member-categories/" + id, """
                { "code": "CAD", "name": "Otro nombre", "description": null,
                  "minAge": 13, "maxAge": 17, "incomeAccountId": %d, "chargesEnrollment": false }
                """.formatted(incomeAccount)), 403, "FORBIDDEN");

        assertThat(categoryCount()).isEqualTo(1);
        assertThat(categoryRow(id).get("name")).isEqualTo("Cadete");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado abierto: la secretaría puede ver las categorías (las necesita el alta de socio)")
    void secretariaVeElListado() {
        long id = createCategory("CAD", "Cadete", 13, 17, incomeAccount, true);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        HttpResponse<String> response = staff.get("/api/member-categories");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findInList(response.body(), id).get("name")).isEqualTo("Cadete");
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.get("/api/member-categories");

        Errors.verify(response, 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createPlanAccount(String numberCode, String name, String type, boolean postable, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, CAST(? AS account_type), ?, ?) RETURNING id",
                Long.class, numberCode, name, type, postable, active);
    }

    /** Crea una categoría con su concepto de cuota por defecto, como quedaría al darla de alta. */
    private long createCategory(String code, String name, Integer minAge, Integer maxAge,
            Long accountId, boolean active) {
        long id = jdbc.queryForObject(
                "INSERT INTO member_categories (code, name, min_age, max_age, income_account_id, is_active) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, code, name, minAge, maxAge, accountId, active);
        jdbc.update("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true)", id);
        return id;
    }

    private long defaultConceptOf(long categoryId) {
        return jdbc.queryForObject(
                "SELECT id FROM billable_concepts WHERE member_category_id = ? AND is_default",
                Long.class, categoryId);
    }

    private void createPrice(long conceptId, String amount, String validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                + "VALUES (?, CAST(? AS numeric), CAST(? AS date))", conceptId, amount, validFrom);
    }

    /** Un socio de la categoría, activo o dado de baja. Devuelve el id del socio. */
    private long createMember(long categoryId, boolean active) {
        int n = jdbc.queryForObject("SELECT count(*) FROM members", Integer.class) + 1;
        Long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Socio', ?) RETURNING id",
                Long.class, "Numero " + n);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2020-01-01', ?) RETURNING id",
                Long.class, person, String.valueOf(100 + n), categoryId,
                active ? "ACTIVE" : "INACTIVE",
                active ? null : java.sql.Date.valueOf("2025-06-30"));
    }

    /** Un cargo de cuota social de la categoría. Devuelve el id del cargo. */
    private long createChargeFor(long categoryId, long accountId, String description) {
        long member = createMember(categoryId, true);
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        Long period = jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) "
                        + "VALUES (2026, 3, DATE '2026-03-10') RETURNING id", Long.class);
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                        + "concept_id, description, amount, income_account_id) "
                        + "VALUES (?, ?, ?, 'MEMBERSHIP', ?, ?, 8500, ?) RETURNING id",
                Long.class, period, member, person, defaultConceptOf(categoryId), description, accountId);
    }

    private Map<String, Object> findInList(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + id + ")]");
        assertThat(found).as("la categoría %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    private Map<String, Object> categoryRow(long id) {
        return jdbc.queryForMap("SELECT * FROM member_categories WHERE id = ?", id);
    }

    private long memberCategory(long memberId) {
        return jdbc.queryForObject("SELECT member_category_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private int categoryCount() {
        return jdbc.queryForObject("SELECT count(*) FROM member_categories", Integer.class);
    }

    /** Convierte un número del JSON (entero, decimal o texto) a BigDecimal para comparar importes. */
    private BigDecimal decimal(Object value) {
        assertThat(value).as("importe en la respuesta").isNotNull();
        return new BigDecimal(value.toString());
    }
}
