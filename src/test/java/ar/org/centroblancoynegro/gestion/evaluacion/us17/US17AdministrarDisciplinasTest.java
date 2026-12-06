package ar.org.centroblancoynegro.gestion.evaluacion.us17;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Tests ocultos de la US-17 · Administrar el catálogo de disciplinas.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles", "Vista previa",
 * "Solo cuentas de ingreso imputables" (el filtro del selector) y la forma de
 * elegir ícono y color son de la pantalla y van en la lista de verificación
 * del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-17 · Administrar el catálogo de disciplinas")
class US17AdministrarDisciplinasTest {

    /** Los 99 íconos de la lista cerrada del contrato. */
    private static final List<String> ICONS = List.of(
            "lucide:football", "lucide:goal", "lucide:basketball", "lucide:volleyball", "lucide:ball-wave",
            "lucide:tennis-ball", "lucide:table-tennis", "lucide:hockey-stick", "lucide:ice-hockey",
            "lucide:rugby-ball", "lucide:football-helmet", "lucide:baseball", "lucide:bowling",
            "lucide:golf-ball", "lucide:person-swimming", "lucide:waves", "lucide:waves-ladder",
            "lucide:ice-skate", "lucide:person-running", "lucide:footprints", "lucide:sport-shoe",
            "lucide:bike", "lucide:person-cycling", "lucide:dumbbell", "lucide:biceps-flexed",
            "lucide:weight", "lucide:boxing-glove", "lucide:hand-fist", "lucide:sword", "lucide:swords",
            "lucide:chess-knight", "lucide:chess-king", "lucide:chess-rook", "lucide:chess-queen",
            "lucide:kayak", "lucide:sailboat", "lucide:mountain", "lucide:tent", "lucide:target",
            "lucide:trophy", "lucide:medal", "lucide:whistle", "lucide:shirt", "lucide:activity",
            "tabler:ball-football", "tabler:play-football", "tabler:ball-basketball",
            "tabler:play-basketball", "tabler:ball-volleyball", "tabler:play-volleyball",
            "tabler:play-handball", "tabler:ball-tennis", "tabler:ping-pong", "tabler:rugby",
            "tabler:ball-american-football", "tabler:ball-baseball", "tabler:cricket",
            "tabler:ball-bowling", "tabler:bowling", "tabler:curling", "tabler:golf", "tabler:disc-golf",
            "tabler:swimming", "tabler:roller-skating", "tabler:ice-skating", "tabler:skateboarding",
            "tabler:run", "tabler:run-sprint", "tabler:jump-rope", "tabler:bike", "tabler:gymnastics",
            "tabler:yoga", "tabler:stretching", "tabler:stretching-2", "tabler:exercise-ball",
            "tabler:barbell", "tabler:dumbbell", "tabler:weight", "tabler:treadmill", "tabler:karate",
            "tabler:chess", "tabler:chess-knight", "tabler:chess-king", "tabler:chess-queen",
            "tabler:chess-rook", "tabler:chess-bishop", "tabler:horse", "tabler:kayak", "tabler:sailboat",
            "tabler:mountain", "tabler:trekking", "tabler:target", "tabler:bow", "tabler:trophy",
            "tabler:medal", "tabler:medal-2", "tabler:olympic-torch", "tabler:shirt-sport",
            "tabler:stopwatch");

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
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (disciplinas, grupos, conceptos, precios, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, disciplines "
                + "RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        admin = loggedIn("admin@gmail.com");
        incomeAccount = createPlanAccount("4.1.2.01.001", "Cuotas de fútbol", "INCOME", true, true);
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos de la disciplina: activas e inactivas, con ícono, color, cuenta, precio y cantidad de grupos")
    void datosDeLaDisciplina() {
        long active = createDiscipline("FUT", "Fútbol", "Escuelita y primera", "tabler:ball-football",
                "#15803D", "9500", incomeAccount, true);
        long inactive = createDiscipline(null, "Hockey", null, "lucide:hockey-stick",
                "#9CA3AF", null, null, false);
        createGroup(active, "Infantiles", incomeAccount, true);
        createGroup(active, "Primera", incomeAccount, false); // inactivo: también cuenta

        HttpResponse<String> response = admin.get("/api/disciplines");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> a = findInList(response.body(), active);
        assertThat(a.get("code")).isEqualTo("FUT");
        assertThat(a.get("name")).isEqualTo("Fútbol");
        assertThat(a.get("description")).isEqualTo("Escuelita y primera");
        assertThat(a.get("icon")).isEqualTo("tabler:ball-football");
        assertThat((String) a.get("colorHex")).isEqualToIgnoringCase("#15803D");
        assertThat(a.get("isActive")).isEqualTo(true);
        assertThat(decimal(a.get("suggestedFeeAmount"))).isEqualByComparingTo("9500");
        Map<String, Object> account = (Map<String, Object>) a.get("incomeAccount");
        assertThat(((Number) account.get("id")).longValue()).isEqualTo(incomeAccount);
        assertThat(account.get("numberCode")).isEqualTo("4.1.2.01.001");
        assertThat(account.get("name")).isEqualTo("Cuotas de fútbol");
        assertThat(((Number) a.get("groupsCount")).intValue()).isEqualTo(2);

        Map<String, Object> i = findInList(response.body(), inactive);
        assertThat(i.get("isActive")).isEqualTo(false);
        assertThat(i.get("code")).isNull();
        assertThat(i.get("description")).isNull();
        assertThat(i.get("suggestedFeeAmount")).isNull();
        assertThat(i.get("incomeAccount")).isNull();
        assertThat(((Number) i.get("groupsCount")).intValue()).isZero();
    }

    // ------------------------------------------------------------------
    //  Crear disciplina
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: con todos los datos queda creada y activa")
    void altaValida() {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": "Fútbol", "description": "Escuelita y primera",
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": 9500, "incomeAccountId": %d }
                """.formatted(incomeAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/disciplines/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Fútbol");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(((Number) JsonPath.read(response.body(), "$.groupsCount")).intValue()).isZero();

        Map<String, Object> row = disciplineRow(id);
        assertThat(row.get("code")).isEqualTo("FUT");
        assertThat(row.get("name")).isEqualTo("Fútbol");
        assertThat(row.get("description")).isEqualTo("Escuelita y primera");
        assertThat(row.get("icon")).isEqualTo("tabler:ball-football");
        assertThat(row.get("color_hex").toString()).isEqualToIgnoringCase("#15803D");
        assertThat(decimal(row.get("suggested_fee_amount"))).isEqualByComparingTo("9500");
        assertThat(((Number) row.get("default_income_account_id")).longValue()).isEqualTo(incomeAccount);
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(findInList(admin.get("/api/disciplines").body(), id).get("name")).isEqualTo("Fútbol");
    }

    @Test
    @DisplayName("Alta válida: el código es opcional, y vacío o con espacios se guarda como vacío")
    void altaSinCodigo() {
        HttpResponse<String> first = admin.post("/api/disciplines", """
                { "code": null, "name": "Natación", "description": null,
                  "icon": "tabler:swimming", "colorHex": "#1D4ED8",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);
        HttpResponse<String> second = admin.post("/api/disciplines", """
                { "code": "   ", "name": "Ajedrez", "description": "  ",
                  "icon": "tabler:chess", "colorHex": "#404040",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(second.statusCode()).isEqualTo(201);
        long firstId = ((Number) JsonPath.read(first.body(), "$.id")).longValue();
        long secondId = ((Number) JsonPath.read(second.body(), "$.id")).longValue();
        assertThat(disciplineRow(firstId).get("code")).isNull();
        assertThat(disciplineRow(secondId).get("code")).isNull();
        assertThat(disciplineRow(secondId).get("description")).isNull();
    }

    @ParameterizedTest(name = "Datos obligatorios: sin {0} se rechaza y se señala el campo")
    @ValueSource(strings = {"name", "icon", "colorHex"})
    void datosObligatorios(String missing) {
        String name = missing.equals("name") ? "\"   \"" : "\"Fútbol\"";
        String icon = missing.equals("icon") ? "null" : "\"tabler:ball-football\"";
        String color = missing.equals("colorHex") ? "null" : "\"#15803D\"";

        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": %s, "description": null,
                  "icon": %s, "colorHex": %s,
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """.formatted(name, icon, color));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly(missing);
        assertThat(disciplineCount()).isZero();
    }

    @Test
    @DisplayName("Ícono de la disciplina: se acepta cada uno de los 99 íconos de la lista")
    void aceptaLosNoventaYNueveIconos() {
        List<String> rejected = new ArrayList<>();
        for (int n = 0; n < ICONS.size(); n++) {
            HttpResponse<String> response = admin.post("/api/disciplines", """
                    { "code": null, "name": "Disciplina %d", "description": null,
                      "icon": "%s", "colorHex": "#15803D",
                      "suggestedFeeAmount": null, "incomeAccountId": null }
                    """.formatted(n, ICONS.get(n)));
            if (response.statusCode() != 201) {
                rejected.add(ICONS.get(n));
            }
        }

        assertThat(rejected).as("íconos de la lista que se rechazaron").isEmpty();
        assertThat(disciplineCount()).isEqualTo(99);
    }

    @ParameterizedTest(name = "Ícono de la disciplina: \"{0}\" no está en la lista y se rechaza")
    @ValueSource(strings = {"lucide:pizza", "football", "tabler:goal", "fontawesome:futbol", "LUCIDE:FOOTBALL"})
    void iconoFueraDeLaLista(String icon) {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "%s", "colorHex": "#15803D",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """.formatted(icon));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("icon");
        assertThat(disciplineCount()).isZero();
    }

    @Test
    @DisplayName("Color de la disciplina: se acepta cualquier color, no solo los sugeridos")
    void cualquierColor() {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": null, "name": "Golf", "description": null,
                  "icon": "tabler:golf", "colorHex": "#7a3e9d",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(disciplineRow(id).get("color_hex").toString()).isEqualToIgnoringCase("#7A3E9D");
    }

    @ParameterizedTest(name = "Color de la disciplina: \"{0}\" no tiene la forma #RRGGBB y se rechaza")
    @ValueSource(strings = {"15803D", "#15803", "#15803DD", "#GG803D", "verde"})
    void colorMalEscrito(String color) {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "%s",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """.formatted(color));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("colorHex");
        assertThat(disciplineCount()).isZero();
    }

    @Test
    @DisplayName("Valores sugeridos opcionales: sin precio ni cuenta se crea igual")
    void valoresSugeridosOpcionales() {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "TEN", "name": "Tenis", "description": null,
                  "icon": "tabler:ball-tennis", "colorHex": "#B45309",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(disciplineRow(id).get("suggested_fee_amount")).isNull();
        assertThat(disciplineRow(id).get("default_income_account_id")).isNull();
    }

    @Test
    @DisplayName("Disciplina sin arancel: el precio 0 se acepta y es distinto de dejarlo vacío")
    void disciplinaSinArancel() {
        HttpResponse<String> free = admin.post("/api/disciplines", """
                { "code": "AJE", "name": "Ajedrez", "description": null,
                  "icon": "tabler:chess", "colorHex": "#404040",
                  "suggestedFeeAmount": 0, "incomeAccountId": null }
                """);
        HttpResponse<String> empty = admin.post("/api/disciplines", """
                { "code": "TEN", "name": "Tenis", "description": null,
                  "icon": "tabler:ball-tennis", "colorHex": "#B45309",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(free.statusCode()).isEqualTo(201);
        assertThat(empty.statusCode()).isEqualTo(201);
        long freeId = ((Number) JsonPath.read(free.body(), "$.id")).longValue();
        long emptyId = ((Number) JsonPath.read(empty.body(), "$.id")).longValue();
        assertThat(decimal(disciplineRow(freeId).get("suggested_fee_amount"))).isEqualByComparingTo("0");

        String list = admin.get("/api/disciplines").body();
        assertThat(decimal(findInList(list, freeId).get("suggestedFeeAmount"))).isEqualByComparingTo("0");
        assertThat(findInList(list, emptyId).get("suggestedFeeAmount")).isNull();
    }

    @Test
    @DisplayName("Precio sugerido negativo: se rechaza y se señala el campo")
    void precioSugeridoNegativo() {
        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": -100, "incomeAccountId": null }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactly("suggestedFeeAmount");
        assertThat(disciplineCount()).isZero();
    }

    @Test
    @DisplayName("Código o nombre repetido: el código repetido se rechaza e informa qué disciplina lo tiene")
    void codigoRepetido() {
        long natacion = createDiscipline("NAT", "Natación", null, "tabler:swimming", "#1D4ED8", null, null, true);

        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "NAT", "name": "Waterpolo", "description": null,
                  "icon": "lucide:waves", "colorHex": "#1D4ED8",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("code");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.discipline.id")).longValue())
                .isEqualTo(natacion);
        assertThat((String) JsonPath.read(response.body(), "$.details.discipline.name")).isEqualTo("Natación");
        assertThat(disciplineCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Código o nombre repetido: el nombre repetido se rechaza sin importar mayúsculas")
    void nombreRepetido() {
        createDiscipline("HOC", "Hockey", null, "lucide:hockey-stick", "#15803D", null, null, false);

        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "HCK", "name": "HOCKEY", "description": null,
                  "icon": "lucide:ice-hockey", "colorHex": "#1D4ED8",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(disciplineCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Código o nombre repetido: si se repiten los dos se señalan los dos, y la disciplina es la del código")
    void codigoYNombreRepetidos() {
        long natacion = createDiscipline("NAT", "Natación", null, "tabler:swimming", "#1D4ED8", null, null, true);
        createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D", null, null, true);

        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "NAT", "name": "Fútbol", "description": null,
                  "icon": "lucide:goal", "colorHex": "#15803D",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactlyInAnyOrder("code", "name");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.discipline.id")).longValue())
                .isEqualTo(natacion);
    }

    @Test
    @DisplayName("Código o nombre repetido: al editar también se rechaza y la disciplina no cambia")
    void repetidoAlEditar() {
        long natacion = createDiscipline("NAT", "Natación", null, "tabler:swimming", "#1D4ED8", null, null, true);
        long id = createDiscipline("WPO", "Waterpolo", null, "lucide:waves", "#1D4ED8", null, null, true);

        HttpResponse<String> response = admin.put("/api/disciplines/" + id, """
                { "code": "NAT", "name": "Waterpolo", "description": null,
                  "icon": "lucide:waves", "colorHex": "#1D4ED8",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("code");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.discipline.id")).longValue())
                .isEqualTo(natacion);
        assertThat(disciplineRow(id).get("code")).isEqualTo("WPO");
    }

    @ParameterizedTest(name = "Cuenta validada: al crear, {0}")
    @ValueSource(strings = {"INACTIVE", "NOT_POSTABLE", "NOT_INCOME"})
    void cuentaInvalidaAlCrear(String reason) {
        long account = switch (reason) {
            case "INACTIVE" -> createPlanAccount("4.1.2.01.009", "Cuotas viejas", "INCOME", true, false);
            case "NOT_POSTABLE" -> createPlanAccount("4.1.2.00.000", "Actividades", "INCOME", false, true);
            default -> createPlanAccount("5.1.1.01.001", "Gastos varios", "EXPENSE", true, true);
        };

        HttpResponse<String> response = admin.post("/api/disciplines", """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": 9500, "incomeAccountId": %d }
                """.formatted(account));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(disciplineCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Editar disciplina
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar nombre o descripción: se ve en el listado y los grupos siguen en la disciplina")
    void editarNombreODescripcion() {
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D", null, null, true);
        long group = createGroup(id, "Infantiles", null, true);

        HttpResponse<String> response = admin.put("/api/disciplines/" + id, """
                { "code": "FUT", "name": "Fútbol 11", "description": "Cancha grande",
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Fútbol 11");
        Map<String, Object> listed = findInList(admin.get("/api/disciplines").body(), id);
        assertThat(listed.get("name")).isEqualTo("Fútbol 11");
        assertThat(listed.get("description")).isEqualTo("Cancha grande");
        assertThat(((Number) listed.get("groupsCount")).intValue()).isEqualTo(1);
        Map<String, Object> groupRow = jdbc.queryForMap("SELECT * FROM discipline_groups WHERE id = ?", group);
        assertThat(((Number) groupRow.get("discipline_id")).longValue()).isEqualTo(id);
        assertThat(groupRow.get("name")).isEqualTo("Infantiles");
    }

    @Test
    @DisplayName("Ícono y color: se pueden cambiar al editar")
    void editarIconoYColor() {
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D", null, null, true);

        HttpResponse<String> response = admin.put("/api/disciplines/" + id, """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "lucide:goal", "colorHex": "#B91C1C",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(disciplineRow(id).get("icon")).isEqualTo("lucide:goal");
        assertThat(disciplineRow(id).get("color_hex").toString()).isEqualToIgnoringCase("#B91C1C");
    }

    @Test
    @DisplayName("Editar la sugerencia no modifica los grupos: conservan su precio y su cuenta")
    void editarLaSugerenciaNoModificaLosGrupos() {
        long other = createPlanAccount("4.1.2.01.002", "Cuotas de actividades", "INCOME", true, true);
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D",
                "9500", incomeAccount, true);
        long group = createGroup(id, "Infantiles", incomeAccount, true);
        long concept = createGroupConcept(group);
        createPrice(concept, "9500", "2026-03-01");

        HttpResponse<String> response = admin.put("/api/disciplines/" + id, """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": 12000, "incomeAccountId": %d }
                """.formatted(other));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(decimal(disciplineRow(id).get("suggested_fee_amount"))).isEqualByComparingTo("12000");
        assertThat(((Number) disciplineRow(id).get("default_income_account_id")).longValue()).isEqualTo(other);
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM discipline_groups WHERE id = ?",
                Long.class, group)).isEqualTo(incomeAccount);
        List<Map<String, Object>> prices = jdbc.queryForList(
                "SELECT amount FROM concept_prices WHERE concept_id = ?", concept);
        assertThat(prices).hasSize(1);
        assertThat(decimal(prices.get(0).get("amount"))).isEqualByComparingTo("9500");
    }

    @Test
    @DisplayName("Cuenta validada: al editar con una cuenta inactiva se rechaza y la cuenta no cambia")
    void cuentaInvalidaAlEditar() {
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D",
                "9500", incomeAccount, true);
        long inactive = createPlanAccount("4.1.2.01.009", "Cuotas viejas", "INCOME", true, false);

        HttpResponse<String> response = admin.put("/api/disciplines/" + id, """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": 9500, "incomeAccountId": %d }
                """.formatted(inactive));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(((Number) disciplineRow(id).get("default_income_account_id")).longValue())
                .isEqualTo(incomeAccount);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo administrador: la secretaría no puede crear ni editar")
    void soloAdministrador() {
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D", null, null, true);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        Errors.verify(staff.post("/api/disciplines", """
                { "code": "TEN", "name": "Tenis", "description": null,
                  "icon": "tabler:ball-tennis", "colorHex": "#B45309",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """), 403, "FORBIDDEN");
        Errors.verify(staff.put("/api/disciplines/" + id, """
                { "code": "FUT", "name": "Otro nombre", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """), 403, "FORBIDDEN");

        assertThat(disciplineCount()).isEqualTo(1);
        assertThat(disciplineRow(id).get("name")).isEqualTo("Fútbol");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado abierto: la secretaría puede ver las disciplinas")
    void secretariaVeElListado() {
        long id = createDiscipline("FUT", "Fútbol", null, "tabler:ball-football", "#15803D", null, null, true);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        HttpResponse<String> response = staff.get("/api/disciplines");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findInList(response.body(), id).get("name")).isEqualTo("Fútbol");
    }

    @Test
    @DisplayName("Disciplina inexistente: editar responde 404 DISCIPLINE_NOT_FOUND")
    void disciplinaInexistente() {
        HttpResponse<String> response = admin.put("/api/disciplines/9999", """
                { "code": "FUT", "name": "Fútbol", "description": null,
                  "icon": "tabler:ball-football", "colorHex": "#15803D",
                  "suggestedFeeAmount": null, "incomeAccountId": null }
                """);

        Errors.verify(response, 404, "DISCIPLINE_NOT_FOUND");
        assertThat(disciplineCount()).isZero();
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.get("/api/disciplines");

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

    private long createDiscipline(String code, String name, String description, String icon,
            String color, String fee, Long accountId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (code, name, description, icon, color_hex, "
                        + "suggested_fee_amount, default_income_account_id, is_active) "
                        + "VALUES (?, ?, ?, ?, ?, CAST(? AS numeric), ?, ?) RETURNING id",
                Long.class, code, name, description, icon, color, fee, accountId, active);
    }

    private long createGroup(long disciplineId, String name, Long accountId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, income_account_id, is_active) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, accountId, active);
    }

    /** El concepto de cuota por defecto del grupo, donde vive su precio. */
    private long createGroupConcept(long groupId) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                        + "VALUES ('ACTIVITY', ?, true) RETURNING id",
                Long.class, groupId);
    }

    private void createPrice(long conceptId, String amount, String validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                + "VALUES (?, CAST(? AS numeric), CAST(? AS date))", conceptId, amount, validFrom);
    }

    private Map<String, Object> findInList(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + id + ")]");
        assertThat(found).as("la disciplina %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    private Map<String, Object> disciplineRow(long id) {
        return jdbc.queryForMap("SELECT * FROM disciplines WHERE id = ?", id);
    }

    private int disciplineCount() {
        return jdbc.queryForObject("SELECT count(*) FROM disciplines", Integer.class);
    }

    /** Convierte un número del JSON (entero, decimal o texto) a BigDecimal para comparar importes. */
    private BigDecimal decimal(Object value) {
        assertThat(value).as("importe en la respuesta").isNotNull();
        return new BigDecimal(value.toString());
    }
}
