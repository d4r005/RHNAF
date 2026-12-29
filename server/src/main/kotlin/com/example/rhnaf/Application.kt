package com.example.rhnaf

import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import com.example.rhnaf.shared.model.Employee
import com.example.rhnaf.shared.model.EmployeeStatus
import com.example.rhnaf.database.DatabaseFactory
import com.example.rhnaf.database.EmployeeTable
import com.example.rhnaf.database.UserTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import com.example.rhnaf.service.HuggingFaceService
import com.example.rhnaf.service.AttendanceUseCase
import com.example.rhnaf.routes.attendanceRouting
import com.example.rhnaf.routes.employeeSyncRouting
import com.example.rhnaf.routes.warehouseRouting
import com.example.rhnaf.routes.shippingRouting
import com.example.rhnaf.routes.prePayrollRouting
import com.example.rhnaf.routes.sapModulesRouting
import com.example.rhnaf.routes.extendedRouting
import com.example.rhnaf.routes.workflowRouting
import com.example.rhnaf.routes.ehsPurgeRouting
import com.example.rhnaf.routes.dc3Routing
import com.example.rhnaf.routes.ehsChecklistRouting
import com.example.rhnaf.routes.ehsIdMaintenanceRouting
import com.example.rhnaf.routes.qisRouting
import com.example.rhnaf.routes.lockerRouting
import com.example.rhnaf.routes.legalPagesRouting
import com.example.rhnaf.routes.ehsRateRouting
import com.example.rhnaf.routes.ehsAlertsRouting
import com.example.rhnaf.routes.ehsCalendarRouting
import com.example.rhnaf.routes.ehsReminderRouting
import com.example.rhnaf.routes.recordatoriosJob
import com.example.rhnaf.routes.ehsContractorRouting
import com.example.rhnaf.routes.ehsActionRouting
import com.example.rhnaf.routes.ehsMetricsRouting
import com.example.rhnaf.routes.legalMatrixRouting
import com.example.rhnaf.routes.ehsDocumentRouting
import com.example.rhnaf.routes.ehsAutoRegisterRouting
import com.example.rhnaf.routes.documentReaderRouting
import com.example.rhnaf.routes.googleDriveRouting
import com.example.rhnaf.auth.Roles
import com.example.rhnaf.auth.requireRoleOr403
import io.ktor.server.request.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.http.content.*
import java.io.File

import com.example.rhnaf.database.IncidentTable
import com.example.rhnaf.database.FerreteriaTable
import com.example.rhnaf.database.RecepcionMPTable
import com.example.rhnaf.database.TarimaTable
import com.example.rhnaf.database.ContenedorChinaTable
import com.example.rhnaf.database.SelloStockTable
import com.example.rhnaf.database.GasConsumoTable
import com.example.rhnaf.database.PersonalTallaTable
import com.example.rhnaf.shared.model.WeeklyIncident
import com.example.rhnaf.shared.model.AttendanceReport

fun main(args: Array<String>): Unit = io.ktor.server.netty.EngineMain.main(args)

/**
 * Rutas que NO requieren autenticación (públicas).
 * - /api/login: autenticación
 * - /api/v1/asistencia/hikvision: webhook de la lectora (recibe eventos automáticos)
 * - /api/v1/asistencia/sync: sincronización desde script local
 */
private val PUBLIC_PATHS = setOf(
    "/api/login",
    // OAuth de Google Drive: el navegador abre estas rutas directo (sin token)
    // porque Google redirige de regreso al callback; si exigieran sesion el
    // flujo de reconexion nunca funciona desde un enlace.
    "/api/v1/google-drive/auth-url",
    "/api/v1/google-drive/callback",
    "/api/v1/google-drive/status",
    "/api/v1/asistencia/hikvision",
    "/api/v1/asistencia/sync",
    // Puente planta-nube (script sync_all.py en la PC local): no tiene usuario de login
    // Diagnostico publico: permite ver si el servidor arranco bien y si la base
    // de datos responde, sin necesidad de credenciales (util cuando el Space
    // falla y solo se ve un error generico).
    "/api/health",
    "/api/v1/asistencia/poll-task",
    "/api/v1/asistencia/update-task",
    "/api/v1/asistencia/backfill-metadata",
    "/api/v1/asistencia/normalize",
    "/api/v1/empleados/sync-device",
    "/api/v1/google-drive/auth-url",
    "/api/v1/google-drive/callback"
)

// Sin esto el navegador puede quedar semanas con la version vieja de
// rhnaf-web.js y "no aparecer" lo nuevo tras un despliegue.
private fun Application.noCacheWebApp() {
    intercept(ApplicationCallPipeline.Plugins) {
        val ruta = call.request.local.uri
        if (ruta == "/" || ruta.endsWith(".js") || ruta.endsWith(".html") || ruta.endsWith(".css")) {
            call.response.headers.append(HttpHeaders.CacheControl, "no-cache")
        }
    }
}

fun Application.module() {
    DatabaseFactory.init()
    noCacheWebApp()
    // Job diario: recordatorios de vencimiento por correo (06:30 del servidor).
    recordatoriosJob()
    
    val hfApiKey = environment.config.propertyOrNull("huggingface.api_key")?.getString() ?: ""
    val hfService = HuggingFaceService(hfApiKey)
    val attendanceUseCase = AttendanceUseCase()

    install(CORS) {
        anyHost()
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        // El frontend lee el nombre del archivo (Content-Disposition) para
        // descargarlo con su nombre real y no con un GUID del blob.
        exposeHeader(HttpHeaders.ContentDisposition)
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Get)
        allowCredentials = true
        allowNonSimpleContentTypes = true
    }

    install(ContentNegotiation) {
        json()
    }

    // ============ MANEJO GLOBAL DE ERRORES ============
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, mapOf(
                "status" to "error",
                "message" to (cause.message ?: "Datos inválidos")
            ))
        }
        exception<NoSuchElementException> { call, cause ->
            call.respond(HttpStatusCode.NotFound, mapOf(
                "status" to "error",
                "message" to (cause.message ?: "Recurso no encontrado")
            ))
        }
        exception<Exception> { call, cause ->
            println("ERROR no manejado: ${cause::class.simpleName}: ${cause.message}")
            cause.printStackTrace()
            call.respond(HttpStatusCode.InternalServerError, mapOf(
                "status" to "error",
                "message" to (cause.message ?: "Error interno del servidor")
            ))
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respond(HttpStatusCode.NotFound, mapOf(
                "status" to "error",
                "message" to "Endpoint no encontrado"
            ))
        }
    }
    
    routing {
        // Diagnostico de salud (publico). Si 'degradado' es true, DATABASE_URL
        // apunta a una base inaccesible y los datos NO se estan persistiendo.
        get("/api/health") {
            call.respond(mapOf(
                "status" to if (DatabaseFactory.degradado) "degradado" else "ok",
                "baseDeDatos" to if (DatabaseFactory.degradado) "memoria-temporal" else "postgres",
                "detalle" to (DatabaseFactory.degradadoMotivo ?: ""),
                "hora" to java.time.LocalDateTime.now().toString()
            ))
        }

        // ============ INTERCEPTOR DE AUTENTICACIÓN ============
        // Valida que todas las peticiones a /api/ tengan un token válido,
        // excepto las rutas públicas definidas arriba.
        intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            
            // Solo validar rutas bajo /api/
            if (!path.startsWith("/api/")) return@intercept
            
            // OPTIONS no necesita auth (preflight CORS)
            if (call.request.httpMethod == HttpMethod.Options) return@intercept
            
            // Rutas públicas (login, webhooks)
            if (path in PUBLIC_PATHS) return@intercept
            
            // Verificar token
            val authHeader = call.request.header(HttpHeaders.Authorization)
            if (authHeader == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf(
                    "status" to "error",
                    "message" to "Token de autenticación requerido"
                ))
                return@intercept finish()
            }
            
            val token = authHeader.removePrefix("Bearer ").trim()
            if (token.isBlank()) {
                call.respond(HttpStatusCode.Unauthorized, mapOf(
                    "status" to "error",
                    "message" to "Token vacío"
                ))
                return@intercept finish()
            }
            
            // Verificar que el usuario existe en la BD
            val user = DatabaseFactory.dbQuery {
                UserTable.selectAll().where { UserTable.email eq token }.singleOrNull()
            }
            
            if (user == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf(
                    "status" to "error",
                    "message" to "Token inválido o usuario no encontrado"
                ))
                return@intercept finish()
            }
            
            // Usuario válido — continuar con la petición
        }

        attendanceRouting(attendanceUseCase)
        employeeSyncRouting()
        warehouseRouting()
        shippingRouting()
        prePayrollRouting()
        sapModulesRouting()
        extendedRouting()
        workflowRouting()
        legalMatrixRouting()
        ehsMetricsRouting()
        ehsActionRouting()
        ehsContractorRouting()
        ehsAlertsRouting()
        ehsCalendarRouting()
        ehsRateRouting()
        ehsReminderRouting()
        ehsPurgeRouting()
        dc3Routing()
        ehsChecklistRouting()
        ehsIdMaintenanceRouting()
        qisRouting()
        lockerRouting()
        legalPagesRouting()
        // Evitar registrar rutas de documentos cuando esa tabla no se migra.
        if (System.getenv("OMIT_EHS_DOCUMENTS") != "true") {
            ehsDocumentRouting()
            ehsAutoRegisterRouting()
        }
        googleDriveRouting()
        documentReaderRouting()

        // Sirve la Web App (Compose HTML) desde una carpeta física
        staticFiles("/", File("static"), index = "index.html")

        route("/api") {
            post("/login") {
                val credentials = call.receive<Map<String, String>>()
                // Normalizar: sin espacios y en minúsculas. Los teclados móviles suelen
                // autocapitalizar la primera letra ("D.trujillo@...") y el login fallaba
                // porque el correo se compara literalmente contra la tabla users.
                val username = (credentials["username"] ?: "").trim().lowercase()
                val password = (credentials["password"] ?: "").trim()
                
                val user = DatabaseFactory.dbQuery {
                    UserTable.selectAll().where { 
                        (UserTable.email.lowerCase() eq username) and 
                        (UserTable.password eq password) 
                    }.singleOrNull()
                }
                
                if (user != null) {
                    call.respond(mapOf(
                        "status" to "success", 
                        "token" to user[UserTable.email],
                        "role" to user[UserTable.role],
                        "name" to user[UserTable.name]
                    ))
                } else {
                    call.respond(HttpStatusCode.Unauthorized, mapOf("status" to "error", "message" to "Credenciales incorrectas"))
                }
            }

            // --- LECTURA (cualquier usuario autenticado) ---

            get("/employees") {
                val employees = DatabaseFactory.dbQuery {
                    EmployeeTable.selectAll().map {
                        Employee(
                            id = it[EmployeeTable.id],
                            firstName = it[EmployeeTable.firstName],
                            lastName = it[EmployeeTable.lastName],
                            position = it[EmployeeTable.position],
                            department = it[EmployeeTable.department],
                            entryDate = it[EmployeeTable.entryDate],
                            status = it[EmployeeTable.status],
                            rfc = it[EmployeeTable.rfc],
                            curp = it[EmployeeTable.curp],
                            nss = it[EmployeeTable.nss],
                            readerId = it[EmployeeTable.readerId],
                            photoUrl = it[EmployeeTable.photoUrl],
                            attritionRisk = it[EmployeeTable.attritionRisk],
                            salary = it[EmployeeTable.salary],
                            sbc = it[EmployeeTable.sbc],
                            exitDate = it[EmployeeTable.exitDate],
                            phone = it[EmployeeTable.phone],
                            supervisor = it[EmployeeTable.supervisor],
                            contractType = it[EmployeeTable.contractType],
                            maritalStatus = it[EmployeeTable.maritalStatus],
                            emergencyContact = it[EmployeeTable.emergencyContact],
                            paymentFrequency = it[EmployeeTable.paymentFrequency],
                            infonavitDescuento = it[EmployeeTable.infonavitDescuento],
                            fondoAhorroPct = it[EmployeeTable.fondoAhorroPct],
                            fonacotDescuento = it[EmployeeTable.fonacotDescuento]
                        )
                    }
                }
                call.respond(employees)
            }

            get("/users") {
                val users = DatabaseFactory.dbQuery {
                    UserTable.selectAll().map {
                        mapOf(
                            "email" to it[UserTable.email],
                            "role" to it[UserTable.role],
                            "name" to it[UserTable.name]
                        )
                    }
                }
                call.respond(users)
            }

            // --- ESCRITURA / BAJA / ELIMINACIÓN (requiere rol) ---

            post("/user/add") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_USERS) == null) return@post
                val data = call.receive<Map<String, String>>()
                DatabaseFactory.dbQuery {
                    UserTable.insert {
                        it[email] = data["email"] ?: ""
                        it[password] = data["password"] ?: ""
                        it[role] = data["role"] ?: "EMPLEADO"
                        it[name] = data["name"] ?: "Usuario Nuevo"
                    }
                }
                call.respond(HttpStatusCode.Created, mapOf("status" to "success"))
            }

            post("/user/update") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_USERS) == null) return@post
                val data = call.receive<Map<String, String>>()
                val email = data["email"] ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "email requerido"))
                DatabaseFactory.dbQuery {
                    UserTable.update({ UserTable.email eq email }) {
                        if (data.containsKey("role")) it[role] = data["role"]!!
                        if (data.containsKey("name")) it[name] = data["name"]!!
                        if (data.containsKey("password")) it[password] = data["password"]!!
                    }
                }
                call.respond(mapOf("status" to "success"))
            }

            delete("/user/{email}") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_USERS) == null) return@delete
                val email = call.parameters["email"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
                DatabaseFactory.dbQuery {
                    UserTable.deleteWhere { UserTable.email eq email }
                }
                call.respond(mapOf("status" to "success"))
            }

            post("/employee/add") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_EMPLOYEES) == null) return@post
                val emp = call.receive<Employee>()
                DatabaseFactory.dbQuery {
                    EmployeeTable.insert {
                        it[id] = emp.id
                        it[firstName] = emp.firstName
                        it[lastName] = emp.lastName
                        it[position] = emp.position
                        it[department] = emp.department
                        it[entryDate] = emp.entryDate
                        it[status] = emp.status
                        it[rfc] = emp.rfc
                        it[curp] = emp.curp
                        it[nss] = emp.nss
                        it[readerId] = emp.readerId ?: emp.id
                        it[photoUrl] = emp.photoUrl
                        it[attritionRisk] = emp.attritionRisk
                        it[salary] = emp.salary
                        it[sbc] = emp.sbc
                        it[exitDate] = emp.exitDate
                        it[phone] = emp.phone
                        it[supervisor] = emp.supervisor
                        it[contractType] = emp.contractType
                        it[maritalStatus] = emp.maritalStatus
                        it[emergencyContact] = emp.emergencyContact
                        it[paymentFrequency] = emp.paymentFrequency ?: com.example.rhnaf.routes.frecuenciaPorDepartamento(emp.department)
                        it[infonavitDescuento] = emp.infonavitDescuento
                        it[fondoAhorroPct] = emp.fondoAhorroPct
                        it[fonacotDescuento] = emp.fonacotDescuento
                    }
                }
                call.respond(HttpStatusCode.Created, mapOf("status" to "success"))
            }

            post("/employee/update") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_EMPLOYEES) == null) return@post
                val emp = call.receive<Employee>()
                DatabaseFactory.dbQuery {
                    EmployeeTable.update({ EmployeeTable.id eq emp.id }) {
                        it[firstName] = emp.firstName
                        it[lastName] = emp.lastName
                        it[position] = emp.position
                        it[department] = emp.department
                        it[entryDate] = emp.entryDate
                        it[status] = emp.status
                        it[rfc] = emp.rfc
                        it[curp] = emp.curp
                        it[nss] = emp.nss
                        it[readerId] = emp.readerId
                        it[photoUrl] = emp.photoUrl
                        it[attritionRisk] = emp.attritionRisk
                        it[salary] = emp.salary
                        it[sbc] = emp.sbc
                        it[exitDate] = emp.exitDate
                        it[phone] = emp.phone
                        it[supervisor] = emp.supervisor
                        it[contractType] = emp.contractType
                        it[maritalStatus] = emp.maritalStatus
                        it[emergencyContact] = emp.emergencyContact
                        it[paymentFrequency] = emp.paymentFrequency ?: com.example.rhnaf.routes.frecuenciaPorDepartamento(emp.department)
                        it[infonavitDescuento] = emp.infonavitDescuento
                        it[fondoAhorroPct] = emp.fondoAhorroPct
                        it[fonacotDescuento] = emp.fonacotDescuento
                    }
                }
                call.respond(mapOf("status" to "success"))
            }

            delete("/employee/{id}") {
                if (requireRoleOr403(call, Roles.CAN_MANAGE_EMPLOYEES) == null) return@delete
                val id = call.parameters["id"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
                DatabaseFactory.dbQuery {
                    EmployeeTable.deleteWhere { EmployeeTable.id eq id }
                }
                call.respond(mapOf("status" to "success"))
            }

            // --- ASISTENCIA Y NÓMINA ---

            post("/attendance/biometric") {
                val data = call.receive<Map<String, String>>()
                val employeeId = data["employeeNo"] ?: data["userId"] ?: "UNKNOWN"
                val authType = data["authType"] ?: "Face"
                val deviceSerial = data["deviceSerial"] ?: "MOBILE_APP"
                
                attendanceUseCase.registerCheckIn(
                    employeeId = employeeId,
                    timestamp = java.time.LocalDateTime.now().toString(),
                    deviceSerial = deviceSerial,
                    verifyMode = authType
                )
                
                call.respond(mapOf(
                    "status" to "success", 
                    "message" to "Asistencia registrada correctamente en el ERP",
                    "timestamp" to System.currentTimeMillis()
                ))
            }
            
            post("/safety/analyze") {
                val params = call.receive<Map<String, String>>()
                val desc = params["description"] ?: ""
                val analysis = hfService.analyzeIncident(desc)
                call.respond(mapOf("analysis" to analysis))
            }

            get("/incidents/week/{week}") {
                val week = call.parameters["week"]?.toIntOrNull() ?: 1
                val incidents = DatabaseFactory.dbQuery {
                    IncidentTable.selectAll().where { IncidentTable.weekNumber eq week }.map {
                        WeeklyIncident(
                            employeeId = it[IncidentTable.employeeId],
                            weekNumber = it[IncidentTable.weekNumber],
                            year = it[IncidentTable.year],
                            attendance = it[IncidentTable.attendance].split(","),
                            punctualityBonus = it[IncidentTable.punctualityBonus],
                            attendanceBonus = it[IncidentTable.attendanceBonus],
                            sundayPremium = it[IncidentTable.sundayPremium],
                            extraHours = it[IncidentTable.extraHours],
                            foodAllowance = it[IncidentTable.foodAllowance],
                            weekendBonus = it[IncidentTable.weekendBonus],
                            perfectAttendance = it[IncidentTable.perfectAttendance],
                            absences = it[IncidentTable.absences],
                            observations = it[IncidentTable.observations],
                            deductions = it[IncidentTable.deductions],
                            pending = it[IncidentTable.pending],
                            infonavit = it[IncidentTable.infonavit],
                            otherDiscounts = it[IncidentTable.otherDiscounts]
                        )
                    }
                }
                call.respond(incidents)
            }

            post("/incidents/save") {
                val incident = call.receive<WeeklyIncident>()
                DatabaseFactory.dbQuery {
                    val exists = IncidentTable.selectAll().where {
                        (IncidentTable.employeeId eq incident.employeeId) and 
                        (IncidentTable.weekNumber eq incident.weekNumber) 
                    }.count() > 0

                    if (exists) {
                        IncidentTable.update({ 
                            (IncidentTable.employeeId eq incident.employeeId) and 
                            (IncidentTable.weekNumber eq incident.weekNumber) 
                        }) {
                            it[attendance] = incident.attendance.joinToString(",")
                            it[punctualityBonus] = incident.punctualityBonus
                            it[attendanceBonus] = incident.attendanceBonus
                            it[sundayPremium] = incident.sundayPremium
                            it[extraHours] = incident.extraHours
                            it[foodAllowance] = incident.foodAllowance
                            it[weekendBonus] = incident.weekendBonus
                            it[perfectAttendance] = incident.perfectAttendance
                            it[absences] = incident.absences
                            it[observations] = incident.observations
                            it[deductions] = incident.deductions
                            it[pending] = incident.pending
                            it[infonavit] = incident.infonavit
                            it[otherDiscounts] = incident.otherDiscounts
                        }
                    } else {
                        IncidentTable.insert {
                            it[employeeId] = incident.employeeId
                            it[weekNumber] = incident.weekNumber
                            it[year] = incident.year
                            it[attendance] = incident.attendance.joinToString(",")
                            it[punctualityBonus] = incident.punctualityBonus
                            it[attendanceBonus] = incident.attendanceBonus
                            it[sundayPremium] = incident.sundayPremium
                            it[extraHours] = incident.extraHours
                            it[foodAllowance] = incident.foodAllowance
                            it[weekendBonus] = incident.weekendBonus
                            it[perfectAttendance] = incident.perfectAttendance
                            it[absences] = incident.absences
                            it[observations] = incident.observations
                            it[deductions] = incident.deductions
                            it[pending] = incident.pending
                            it[infonavit] = incident.infonavit
                            it[otherDiscounts] = incident.otherDiscounts
                        }
                    }
                }
                call.respond(mapOf("status" to "success"))
            }

            post("/employee/ocr") {
                val multipart = call.receiveMultipart()
                var imageBytes: ByteArray? = null
                
                multipart.forEachPart { part ->
                    if (part is PartData.FileItem) {
                        imageBytes = part.streamProvider().readBytes()
                    }
                    part.dispose()
                }

                if (imageBytes != null) {
                    val extractedText = hfService.extractTextFromImage(imageBytes!!)
                    call.respond(mapOf("extractedText" to extractedText))
                } else {
                    call.respond(HttpStatusCode.BadRequest, "No se encontró imagen en la petición")
                }
            }
        }
    }
}
