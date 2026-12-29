package com.example.rhnaf.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.*
import com.example.rhnaf.shared.model.EmployeeStatus
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

object DatabaseFactory {
    // true cuando DATABASE_URL existe pero no se pudo conectar y se arranco en H2.
    @Volatile var degradado: Boolean = false
        private set
    @Volatile var degradadoMotivo: String? = null
        private set

    fun init() {
        // --------------------------------------------------------------
        // Persistencia real: si existe DATABASE_URL (Postgres, ej. Neon/
        // Supabase) la usamos — así los datos NO se pierden en cada
        // redeploy del contenedor en Hugging Face. Si no está configurada,
        // caemos a H2 en archivo local SOLO para desarrollo.
        //
        // Formato esperado de DATABASE_URL:
        //   postgres://usuario:password@host:5432/nombre_db
        // (el formato típico que dan Neon/Supabase/Render). Lo convertimos
        // al formato jdbc:postgresql:// que espera el driver.
        // --------------------------------------------------------------
        val rawDatabaseUrl = System.getenv("DATABASE_URL")

        // Si Postgres no responde (proyecto de Supabase borrado/pausado, DNS que no
        // resuelve, red caida), ANTES el proceso moria en el arranque con
        // PSQLException + HikariPool.checkFailFast y el Space quedaba en
        // RUNTIME_ERROR sin servir ni el login. Ahora degradamos a H2 en memoria
        // para que la aplicacion arranque y el problema se vea en /api/health en
        // lugar de un crash opaco. IMPORTANTE: en modo degradado los datos NO se
        // persisten; hay que corregir DATABASE_URL.
        val database = if (!rawDatabaseUrl.isNullOrBlank()) {
            try {
                val (jdbcUrl, user, password) = parsePostgresUrl(rawDatabaseUrl)
                println("[DatabaseFactory] Usando Postgres persistente en ${jdbcUrl.substringBefore("?")}")
                val ds = createHikariDataSource(jdbcUrl, "org.postgresql.Driver", user, password)
                // Fuerza una conexion real AHORA para detectar credenciales/DNS malos
                // en el arranque y poder degradar en vez de fallar mas adelante.
                ds.connection.use { it.createStatement().use { st -> st.execute("SELECT 1") } }
                Database.connect(ds)
            } catch (e: Exception) {
                degradado = true
                degradadoMotivo = (e.message ?: e.toString()).take(300)
                println("================================================================")
                println("[DatabaseFactory] ERROR CRITICO DE BASE DE DATOS")
                println("[DatabaseFactory] DATABASE_URL configurada pero inaccesible: $degradadoMotivo")
                println("[DatabaseFactory] El servidor arranca en MODO DEGRADADO (H2 en memoria).")
                println("[DatabaseFactory] Los datos NO se guardaran hasta corregir DATABASE_URL.")
                println("================================================================")
                Database.connect(createHikariDataSource("jdbc:h2:mem:degradado;DB_CLOSE_DELAY=-1", "org.h2.Driver"))
            }
        } else {
            println("[DatabaseFactory] ADVERTENCIA: DATABASE_URL no configurada, usando H2 local (./build/db). Esto se BORRA en cada redeploy.")
            Database.connect(createHikariDataSource("jdbc:h2:file:./build/db", "org.h2.Driver"))
        }

        // Si la base esta en modo solo-lectura (ej. Supabase por cuota de
        // almacenamiento excedida) SchemaUtils/los seeds de abajo lanzan
        // PSQLException y ANTES no estaba capturado -> tumbaba el proceso
        // completo en el arranque (ni siquiera login funcionaba). Ahora
        // degradamos a modo lectura: la app arranca y sirve lo que ya hay,
        // en vez de crashear.
        try {
        transaction(database) {
            val managedTables = listOf(EmployeeTable, AttendanceLogTable, IncidentTable, DebugLogTable, WarehouseInventoryTable, WarehouseIncomingLogTable, ShipmentTable, ShipmentSummaryTable, UserTable, JournalEntryTable, CostCenterTable, PurchaseOrderTable, ProductionOrderTable, QualityInspectionTable, MaintenanceOrderTable, WarehouseTaskTable, RecruitmentVacancyTable, CustomsDeclarationTable, SafetyInspectionTable, SafetyIncidentTable, WorkPermitTable, PpeDeliveryTable, SafetyTrainingTable, EmergencyDrillTable, RiskMatrixTable, AccessAuditLogTable, EnvironmentalWasteTable, OccupationalHealthTable, ChemicalInventoryTable, ShiftTable, AttendancePolicyTable, EmployeeShiftTable, JustificationTable, PrePayrollTable, PayrollOverrideTable, SystemTaskTable, WarehouseLocationTable, WarehouseOutgoingLogTable, WarehouseAuditTable, OrderTable, DeliveryRouteTable, TraceabilityEventTable, FerreteriaTable, RecepcionMPTable, TarimaTable, ContenedorChinaTable, SelloStockTable, GasConsumoTable, PersonalTallaTable, ApprovalWorkflowTable, DocumentLogTable, LegalMatrixTable, EhsActionTable, EhsContractorTable, EhsRatePeriodTable, Dc3ConstanciaTable, EhsCustomEventTable, EhsChecklistTable, EhsChecklistItemTable,LegalMatrixRefTable, LegalMatrixDocTable, EhsReminderLogTable, QisDocumentTable, QisChangeLogTable, LockerTable, LockerHistoryTable) +
                if (System.getenv("OMIT_EHS_DOCUMENTS") == "true") emptyList() else listOf(EhsDocumentTable)
            SchemaUtils.createMissingTablesAndColumns(*managedTables.toTypedArray())

            // MIGRACION: createMissingTablesAndColumns NO amplia columnas ya existentes,
            // solo agrega tablas/columnas faltantes. attendance_logs.device_serial y
            // .verify_mode se quedaron muy angostos (varchar(50)/(30)) para lo que la
            // lectora real manda (deviceName y currentVerifyMode pueden ser mas largos
            // que los valores de prueba), causando "value too long for type character
            // varying" -> 500 al sincronizar el historico real. Ampliamos explicitamente
            // aqui (idempotente, seguro de correr en cada arranque).
            if (!rawDatabaseUrl.isNullOrBlank()) {
                // MIGRACION: ficha de empleado completa (sueldos, SBC, datos personales).
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS salary DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS sbc DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS exit_date VARCHAR(20)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS phone VARCHAR(30)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS supervisor VARCHAR(150)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS contract_type VARCHAR(60)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS marital_status VARCHAR(40)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS emergency_contact VARCHAR(150)") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS payment_frequency VARCHAR(20) DEFAULT 'Semanal'") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS infonavit_descuento DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS fondo_ahorro_pct DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE employees ADD COLUMN IF NOT EXISTS fonacot_descuento DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE payroll_overrides ADD COLUMN IF NOT EXISTS fonacot DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE payroll_overrides ADD COLUMN IF NOT EXISTS infonavit DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE payroll_overrides ADD COLUMN IF NOT EXISTS fondo_ahorro DOUBLE PRECISION") }
                runCatching { exec("ALTER TABLE payroll_overrides ADD COLUMN IF NOT EXISTS dias_proyectados INTEGER DEFAULT 0") }
                runCatching { exec("ALTER TABLE attendance_logs ALTER COLUMN device_serial TYPE VARCHAR(150)") }
                runCatching { exec("ALTER TABLE attendance_logs ALTER COLUMN verify_mode TYPE VARCHAR(100)") }
                runCatching { exec("ALTER TABLE attendance_logs ALTER COLUMN employee_id TYPE VARCHAR(100)") }
                // MIGRACION: columnas nuevas de la matriz legal (permiso critico
                // y biblioteca legal con URL al texto oficial de la norma).
                // Idempotente: ADD COLUMN IF NOT EXISTS.
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS es_critico BOOLEAN DEFAULT FALSE") }
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS url_norma VARCHAR(500) DEFAULT ''") }
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS sub_categoria VARCHAR(100) DEFAULT ''") }
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS tipo_obligacion VARCHAR(60) DEFAULT ''") }
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS autoridad VARCHAR(200) DEFAULT ''") }
                runCatching { exec("ALTER TABLE ehs_legal_matrix ADD COLUMN IF NOT EXISTS responsable_email VARCHAR(200) DEFAULT ''") }
                // MIGRACION: agrupar los 24 catalogos precargados en subcategorias
                // y clasificar el tipo de obligacion (solo rellena filas vacias).
                runCatching { exec("UPDATE ehs_legal_matrix SET sub_categoria = CASE clave WHEN 'NOM-002-STPS-2010' THEN 'Protección contra incendios' WHEN 'NOM-004-STPS-1999' THEN 'Maquinaria y equipo' WHEN 'NOM-006-STPS-2014' THEN 'Manejo de materiales' WHEN 'NOM-009-STPS-2011' THEN 'Trabajos en altura' WHEN 'NOM-020-STPS-2011' THEN 'Recipientes a presión' WHEN 'NOM-022-STPS-2015' THEN 'Electricidad estática' WHEN 'NOM-026-STPS-2008' THEN 'Señalización' WHEN 'NOM-028-STPS-2012' THEN 'Procesos químicos' WHEN 'NOM-029-STPS-2011' THEN 'Instalaciones eléctricas' WHEN 'NOM-001-STPS-2008' THEN 'Instalaciones' WHEN 'NOM-010-STPS-2014' THEN 'Agentes químicos' WHEN 'NOM-011-STPS-2001' THEN 'Ruido' WHEN 'NOM-015-STPS-2001' THEN 'Condiciones térmicas' WHEN 'NOM-017-STPS-2008' THEN 'Equipo de protección personal' WHEN 'NOM-019-STPS-2011' THEN 'Comisiones de seguridad' WHEN 'NOM-025-STPS-2008' THEN 'Iluminación' WHEN 'NOM-030-STPS-2009' THEN 'Servicios preventivos' WHEN 'PIPC' THEN 'Programa interno' WHEN 'Dictamen de Riesgo' THEN 'Dictamen' WHEN 'LAU' THEN 'Licencia ambiental' WHEN 'Registro Generador RP' THEN 'Registro de residuos' WHEN 'Manifiesto RP' THEN 'Manifiesto de residuos' ELSE sub_categoria END, tipo_obligacion = CASE clave WHEN 'PIPC' THEN 'Programa' WHEN 'Dictamen de Riesgo' THEN 'Dictamen' WHEN 'LAU' THEN 'Permiso' WHEN 'Registro Generador RP' THEN 'Registro' WHEN 'Manifiesto RP' THEN 'Manifiesto' ELSE 'Cumplimiento continuo' END, autoridad = CASE categoria WHEN 'STPS' THEN 'Secretaría del Trabajo y Previsión Social (STPS)' WHEN 'SEMARNAT' THEN 'SEMARNAT' WHEN 'PROFEPA' THEN 'PROFEPA' WHEN 'ProteccionCivil' THEN 'Protección Civil' ELSE autoridad END WHERE sub_categoria = '' AND tipo_obligacion = ''") }
            }

            // SEGURIDAD: Supabase Advisor marca como CRITICO cualquier tabla en el
            // esquema public sin Row Level Security. Esta app nunca se consulta via
            // el API REST publico de Supabase (anon/authenticated) - todo el acceso
            // real pasa por este backend Ktor con su propio Bearer auth, usando la
            // conexion Postgres directa (rol propietario/superuser, que SIEMPRE
            // sigue viendo todas las filas aunque RLS este activo). Por eso activar
            // RLS sin policies es la correccion correcta: bloquea el API publico de
            // Supabase (anon/authenticated) y no afecta en nada a esta app.
            // Idempotente y seguro de correr en cada arranque.
            if (!rawDatabaseUrl.isNullOrBlank()) {
                val publicTablesRequiringRls = listOf(
                    "attendance_logs", "co_cost_centers", "contenedor_china", "debug_logs",
                    "ehs_action_plans", "ehs_contractors", "ehs_matrix_docs", "ehs_matrix_refs", "ehs_reminder_log", "ehs_rate_periods", "ehs_chemical_inventory", "ehs_documents", "ehs_emergency_drills",
                    "ehs_environmental_waste", "ehs_legal_matrix", "ehs_occupational_health",
                    "ehs_ppe_deliveries", "ehs_risk_matrix", "ehs_safety_incidents",
                    "ehs_safety_inspections", "ehs_safety_trainings", "ehs_work_permits", "ehs_dc3_constancias", "ehs_custom_events", "ehs_checklists", "ehs_checklist_items",
                    "employees", "ewm_warehouse_tasks", "ferreteria", "fi_journal_entries",
                    "gas_consumo", "grc_access_audit_log", "gts_customs_declarations",
                    "hcm_recruitment_vacancies", "incidents", "mm_purchase_orders",
                    "personal_talla", "pm_maintenance_orders", "pp_employee_shifts",
                    "pp_justifications", "pp_policies", "pp_pre_payroll", "pp_production_orders",
                    "pp_shifts", "qm_quality_inspections", "qis_documents", "qis_change_log", "recepcion_mp", "sello_stock",
                    "shipment_summary", "shipments", "shipping_delivery_routes",
                    "shipping_orders", "shipping_traceability_events", "sys_document_log",
                    "system_tasks", "tarimas", "users", "warehouse_audit",
                    "warehouse_incoming_log", "warehouse_inventory", "warehouse_location",
                    "warehouse_outgoing_log", "wf_approvals"
                )
                publicTablesRequiringRls.forEach { table ->
                    runCatching { exec("ALTER TABLE IF EXISTS $table ENABLE ROW LEVEL SECURITY") }
                }
            }

            // CARGA DE USUARIOS DEL SISTEMA (ADMIN/OPERACIONES)
            if (UserTable.selectAll().empty()) {
                val systemUsers = listOf(
                    listOf("d.trujillo@brancoindustries.com", "Branco2025", "ADMIN", "Dario Robles"),
                    listOf("arni.oziel@brancoindustries.com", "Branco2025", "RH", "Arni Oziel"),
                    listOf("carlos.canizales@brancoindustries.com", "Branco2025", "ALMACEN", "Carlos Canizales"),
                    listOf("andrea.cortes@brancoindustries.com", "Branco2025", "IMPORT_EXPORT", "Andrea Cortes"),
                    listOf("liliana.elizabeth@brancoindustries.com", "Branco2025", "IMPORT_EXPORT", "Liliana Elizabeth"),
                    listOf("finanzas@brancoindustries.com", "Branco2025", "ADMIN", "Finanzas")
                )
                systemUsers.forEach { u ->
                    UserTable.insert {
                        it[email] = u[0]
                        it[password] = u[1]
                        it[role] = u[2]
                        it[name] = u[3]
                    }
                }
            }

            // LIMPIEZA Y CARGA DE PERSONAL COMPLETO (SEGÚN EXCEL)
            if (EmployeeTable.selectAll().empty()) {
                val fullStaff = listOf(
                    listOf("114", "Canizales Julian Carlos", "Almacenista", "24/01/2023"),
                    listOf("163", "Cruz Del Angel Gregorio", "Líder de producción", "03/08/2023"),
                    listOf("171", "Canizales Hernandez Carlos Jose", "Operador General", "21/08/2023"),
                    listOf("184", "Cordova Amaro Flor Michel", "Operador General", "14/09/2023"),
                    listOf("206", "Hernandez Moreno Miguel Angel", "Operador General", "28/09/2023"),
                    listOf("220", "Hernandez Ciriaco Adelaida", "Operador General", "25/10/2023"),
                    listOf("221", "Diaz Oviedo Eduardo", "Líder de producción", "25/10/2023"),
                    listOf("334", "Gregorio Aguilar Elidet", "Inspector de Calidad", "08/02/2024"),
                    listOf("341", "Medrano Rodriguez Juan Francisco", "Operador General", "02/12/2024"),
                    listOf("343", "Alvarado Lara Josefina Marleny", "Operador General", "10/02/2024"),
                    listOf("350", "Lopez Castillo Paola Yamileth", "Operador General", "13/02/2024"),
                    listOf("355", "Morales Diaz Perla Joshelin", "Operador General", "22/02/2024"),
                    listOf("378", "Vazquez Madrigal Salvador", "Operador General", "04/03/2024"),
                    listOf("395", "Herrera Martinez Amanda Sorely", "Operador General", "04/03/2024"),
                    listOf("417", "Corpus Salas Yarely Vanessa", "Operador General", "28/03/2024"),
                    listOf("447", "Moreno Moreno Benito", "Inspector de Calidad", "27/06/2024"),
                    listOf("450", "Gonzalez De La O Abraham", "Operador General", "18/07/2024"),
                    listOf("460", "Gonzalez Cobos Mariana", "Operador General", "18/07/2024"),
                    listOf("472", "Hernandez Hernandez Amadita", "Operador General", "12/07/2024"),
                    listOf("475", "Marin Ramirez Miguel Angel", "Operador General", "13/11/2023"),
                    listOf("478", "Lopez Mascareñas Senui Arani", "Operador General", "21/08/2024"),
                    listOf("479", "Barragan Hernandez Gabriela Guadalupe", "Operador General", "28/08/2024"),
                    listOf("490", "Hernandez Borjon Gema Citlaly", "Operador General", "12/02/2026"),
                    listOf("498", "Antonio Gregorio Oliveth", "Operador General", "03/04/2025"),
                    listOf("987", "Sauceda Llanas Cynthia Esmeralda", "Almacenista", "11/06/2024"),
                    listOf("988", "Ramirez Aguirre Yahir", "Montacarguista", "08/01/2026"),
                    listOf("997", "HERNANDEZ ANTONIO MARIO", "Operador General", "13/01/2026"),
                    listOf("1007", "ZAPATA LOPEZ EVELIN ODALYS", "Operador General", "29/01/2026"),
                    listOf("1009", "HERNANDEZ SERVANTES CRISTINA", "Operador General", "03/02/2026"),
                    listOf("1011", "AGUIRRE HERNANDEZ ARACELI", "Operador General", "03/02/2026"),
                    listOf("1023", "Garcia Guerra Alfredo", "Operador General", "19/02/2026"),
                    listOf("1029", "Palomo Castillo Lucero Berenice", "Operador General", "03/02/2026"),
                    listOf("1032", "Santiago Domingo Anastacio", "Operador General", "04/03/2026"),
                    listOf("1042", "Garcia Serrato Ashly Aily", "Operador General", "04/03/2026"),
                    listOf("1044", "Martinez Garcia Yesenia", "Operador General", "22/02/2026"),
                    listOf("1045", "Armenta Resendiz Mauricio", "Operador General", "04/03/2026"),
                    listOf("1047", "Duarte Orozco Miguel Angel", "Inspector de Calidad", "04/03/2026"),
                    listOf("1048", "Monroy Palacios Diana Guadalupe", "Operador General", "04/03/2026"),
                    listOf("1049", "del Angel Reyna Elizabeth", "Operador General", "04/03/2026"),
                    listOf("1050", "Sanchez Rivero Janett", "Montacarguista", "07/03/2026"),
                    listOf("1051", "Genaro Fernandez Priscilla", "Operador General", "12/03/2026"),
                    listOf("1054", "Torres Barbosa Karla Yadira", "Operador General", "12/03/2026"),
                    listOf("1055", "Reyna Hernandez Brenda Alejandra", "Operador General", "12/03/2026"),
                    listOf("1057", "Diaz Alarcon David", "Operador General", "12/03/2026"),
                    listOf("1060", "Hernandez Hernandez Sandra Concepcion", "Operador General", "19/03/2026"),
                    listOf("1064", "Suarez Romero Roberto Jose", "Operador General", "26/03/2026"),
                    listOf("1067", "Guemes Garcia Fabiola", "Operador General", "25/03/2026"),
                    listOf("1073", "Rodriguez Lopez Maria Guadalupe", "Operador General", "14/04/2026"),
                    listOf("1074", "Huerta Mendoza Jose Ramiro", "Operador General", "15/04/2026"),
                    listOf("1077", "De Leon Herrera Margarita", "Operador General", "13/04/2026"),
                    listOf("1082", "DUARTE MONRROY YANETH ALEXANDRA", "Operador General", "23/04/2026"),
                    listOf("1085", "Acosta Juarez Erik Gamaliel", "Operador General", "23/04/2026"),
                    listOf("1087", "Lopez Gonzalez Josue Efrain", "Operador General", "27/04/2026"),
                    listOf("1088", "Hernandez Martinez Vanessa", "Operador General", "27/04/2026"),
                    listOf("1089", "Adolfo Angel Castillo Martinez", "Operador General", "04/05/2026"),
                    listOf("1090", "LUZ MARIA ORTEGA RUIZ", "Operador General", "04/05/2026"),
                    listOf("1091", "JESUS ALBERTO LOPEZ MASCAREÑAS", "Montacarguista", "08/05/2026"),
                    listOf("1093", "ELDINA DROUAILLET ALEJANDRO", "Operador General", "08/05/2026"),
                    listOf("1094", "HEIDY NAOMY ROMAN CAMPOS", "Operador General", "08/05/2026"),
                    listOf("1095", "VICTOR ALEXANDRO HERNANDEZ", "Operador General", "08/05/2026"),
                    listOf("1096", "CINTIA CAROLINA SALDAÑA PANTOJA", "Operador General", "13/05/2026"),
                    listOf("162", "Zhao Yun", "Director", "19/07/2023"),
                    listOf("164", "Yang Longan", "Técnico Eléctrico", "07/08/2023"),
                    listOf("165", "Huynh Le Phuoc Thien", "Técnico de Mantenimiento", "26/05/2025"),
                    listOf("166", "Do Thi Phuong", "Técnico de Calidad", "29/12/2025"),
                    listOf("167", "Nguyen Van Ngoc", "Técnico de Mantenimiento", "10/08/2023"),
                    listOf("168", "Nguyen Thanh Hong", "Técnico de Mantenimiento", "07/04/2025"),
                    listOf("272", "Pham Khac Nhu", "Operador General", "29/12/2025"),
                    listOf("274", "Wang Zhixiang", "Técnico de Mantenimiento", "14/12/2023"),
                    listOf("364", "Cen He", "Técnico de Mantenimiento", "21/02/2024"),
                    listOf("365", "Cao Yanyun", "Comprador", "21/02/2024"),
                    listOf("366", "Wang Jie", "Técnico de Mantenimiento", "21/04/2025"),
                    listOf("502", "Wu Yurong", "Técnico de Mantenimiento", "19/05/2025"),
                    listOf("503", "Zhao Jinsong", "Líder", "26/05/2025"),
                    listOf("504", "Pan Lihua", "Logística", "22/12/2025"),
                    listOf("506", "Dong Binbin", "Técnico de Mantenimiento", "22/12/2025"),
                    listOf("508", "Tran Thi Huyen", "Técnico de Calidad", "21/07/2025"),
                    listOf("510", "Zhu Ping", "Técnico de Mantenimiento", "11/09/2025"),
                    listOf("10009", "Robles Trujillo Jesus Dario", "Coordinador de EHS", "29/07/2024")
                )

                fullStaff.forEach { s ->
                    EmployeeTable.insert {
                        it[id] = s[0]
                        val names = s[1].split(" ")
                        it[firstName] = names.lastOrNull() ?: ""
                        it[lastName] = names.dropLast(1).joinToString(" ")
                        it[position] = s[2]
                        it[department] = "General"
                        it[entryDate] = s[3]
                        it[status] = EmployeeStatus.ACTIVE
                        it[readerId] = s[0]
                    }
                }
            }
        }
        } catch (e: Exception) {
            println("[DatabaseFactory] ADVERTENCIA: no se pudo crear/migrar esquema o cargar seeds " +
                "(posible base de datos en modo solo-lectura, ej. cuota de Supabase excedida). " +
                "La app sigue arrancando en modo lectura. Detalle: ${e.message}")
        }
    }

    // Convierte una URL estilo postgres://user:pass@host:port/dbname
    // (formato de Neon/Supabase/Render) al formato jdbc:postgresql://... que
    // espera el driver, separando usuario y password. Soporta contraseñas con '@'.
    private fun parsePostgresUrl(raw: String): Triple<String, String, String> {
        val cleaned = raw.removePrefix("postgres://").removePrefix("postgresql://")
        val lastAtIndex = cleaned.lastIndexOf('@')
        require(lastAtIndex > 0) {
            "DATABASE_URL invalida: se esperaba el formato completo " +
            "postgresql://usuario:password@host:puerto/basededatos"
        }
        val credentials = cleaned.substring(0, lastAtIndex)
        val hostPart = cleaned.substring(lastAtIndex + 1)

        val firstColonIndex = credentials.indexOf(':')
        require(firstColonIndex > 0) {
            "DATABASE_URL invalida: falta 'usuario:password' antes del @"
        }
        val user = credentials.substring(0, firstColonIndex)
        val password = credentials.substring(firstColonIndex + 1)

        // hostPart puede traer ?sslmode=require etc, lo dejamos pasar tal cual.
        // Forzamos sslmode=require si no viene en el query string para seguridad.
        // Agregamos prepareThreshold=0 para compatibilidad con PgBouncer (Supabase Transaction Pooler)
        var jdbcUrl = "jdbc:postgresql://$hostPart"
        if (!hostPart.contains("?")) {
            jdbcUrl += "?sslmode=require&prepareThreshold=0"
        } else {
            if (!hostPart.contains("sslmode")) jdbcUrl += "&sslmode=require"
            if (!hostPart.contains("prepareThreshold")) jdbcUrl += "&prepareThreshold=0"
        }
        return Triple(jdbcUrl, user, password)
    }

    private fun createHikariDataSource(
        url: String,
        driver: String,
        user: String? = null,
        password: String? = null
    ) = HikariDataSource(HikariConfig().apply {
        driverClassName = driver
        jdbcUrl = url
        if (user != null) username = user
        if (password != null) this.password = password
        
        // Optimización para Hugging Face / Supabase Pooler
        maximumPoolSize = 5
        minimumIdle = 1
        idleTimeout = 30000
        connectionTimeout = 20000
        maxLifetime = 1800000
        
        isAutoCommit = false
        // TRANSACTION_REPEATABLE_READ puede causar conflictos con PgBouncer en modo transaccion
        // al intentar resetear el estado de la conexion. Usamos el default del driver.
        // transactionIsolation = "TRANSACTION_REPEATABLE_READ" 
        validate()
    })

    suspend fun <T> dbQuery(block: suspend () -> T): T =
        newSuspendedTransaction(Dispatchers.IO) { block() }
}
