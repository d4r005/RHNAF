import androidx.compose.runtime.*
import org.jetbrains.compose.web.dom.*
import org.jetbrains.compose.web.css.*
import org.jetbrains.compose.web.attributes.*
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.browser.window
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import com.example.rhnaf.shared.model.*

/**
 * Listado de Lockers (EHS y RH).
 *
 * Tabla de casilleros con asignar / liberar / llave copia. La BITACORA de cada
 * casillero conserva a TODAS las personas a quienes les ha pertenecido, aunque
 * ya este libre. Se puede importar el listado maestro (Excel) o subir cualquier
 * documento: se guarda en Google Drive (Lockers/AAAA).
 */

// Sube un archivo (multipart) a una ruta de lockers y devuelve el JSON de respuesta.
private suspend fun subirArchivoLockers(path: String, file: org.w3c.files.File, extra: Map<String, String>): dynamic =
    suspendCoroutine { cont ->
        val form = js("new FormData()")
        extra.forEach { (k, v) -> form.append(k, v) }
        form.append("file", file, file.name)
        val options = js("({})")
        options.method = "POST"
        options.headers = js("({})")
        options.headers.Authorization = "Bearer $apiAuthToken"
        options.body = form
        window.asDynamic().fetch("$BACKEND_URL$path", options).then(
            { response: dynamic ->
                response.json().then(
                    { result: dynamic ->
                        if (response.ok) cont.resume(result)
                        else cont.resumeWithException(IllegalStateException(result.message?.toString() ?: "HTTP ${response.status}"))
                    },
                    { _: dynamic -> cont.resumeWithException(IllegalStateException("Respuesta ilegible del servidor")) }
                )
            },
            { _: dynamic -> cont.resumeWithException(IllegalStateException("Error de red al subir")) }
        )
    }

private fun fechaOk(s: String) = s.isBlank() || Regex("""^\d{2}/\d{2}/\d{4}$""").matches(s)

// Conversion entre el valor del selector nativo de fecha (aaaa-mm-dd) y el
// formato que guarda la base (dd/MM/aaaa).
private fun isoDeDdmm(s: String): String {
    val m = Regex("""^(\d{2})/(\d{2})/(\d{4})$""").find(s.trim()) ?: return ""
    return "${m.groupValues[3]}-${m.groupValues[2]}-${m.groupValues[1]}"
}

private fun ddmmDeIso(iso: String): String {
    val m = Regex("""^(\d{4})-(\d{2})-(\d{2})$""").find(iso.trim()) ?: return ""
    return "${m.groupValues[3]}/${m.groupValues[2]}/${m.groupValues[1]}"
}

// Ventana emergente usada para capturar datos de un casillero. En telefono y
// tablet el formulario dentro de la tabla quedaba fuera de la pantalla; asi
// el panel siempre se ve completo y se puede desplazar.
@Composable
private fun LockerModal(titulo: String, subtitulo: String, onClose: () -> Unit, contenido: @Composable () -> Unit) {
    Div({
        style {
            position(Position.Fixed); top(0.px); left(0.px)
            width(100.vw); height(100.vh)
            backgroundColor(Color("rgba(15,23,42,0.6)"))
            display(DisplayStyle.Flex); alignItems(AlignItems.Center); justifyContent(JustifyContent.Center)
            padding(12.px); property("box-sizing", "border-box"); property("z-index", "1200")
        }
    }) {
        Div({
            style {
                backgroundColor(Color.white); borderRadius(12.px)
                width(560.px); maxWidth("96vw"); maxHeight("90vh"); overflowY("auto")
                padding(18.px); property("box-sizing", "border-box")
                property("box-shadow", "0 24px 48px rgba(0,0,0,0.35)")
            }
        }) {
            Div({ style { display(DisplayStyle.Flex); alignItems(AlignItems.Center); justifyContent(JustifyContent.SpaceBetween); marginBottom(12.px); gap(8.px) } }) {
                Div {
                    Div({ style { fontWeight("700"); fontSize(16.px); color(Color("#0f172a")) } }) { Text(titulo) }
                    if (subtitulo.isNotBlank()) {
                        Div({ style { fontSize(12.px); color(Color("#64748b")); marginTop(2.px) } }) { Text(subtitulo) }
                    }
                }
                Button({
                    style {
                        padding(2.px, 9.px); backgroundColor(Color("#e2e8f0")); color(Color("#0f172a"))
                        property("border", "none"); borderRadius(6.px); cursor("pointer"); fontSize(16.px)
                    }
                    onClick { onClose() }
                }) { Text("\u2715") }
            }
            contenido()
        }
    }
}

@Composable
private fun ModalEtiqueta(texto: String) {
    Div({ style { fontSize(12.px); fontWeight("600"); color(Color("#475569")); marginBottom(4.px) } }) { Text(texto) }
}

// Campo de texto del modal. fontSize 16 evita que iOS haga zoom al enfocar.
@Composable
private fun ModalCampo(etiqueta: String, valor: String, onValor: (String) -> Unit, marcador: String = "") {
    Div({ style { marginBottom(10.px) } }) {
        ModalEtiqueta(etiqueta)
        Input(InputType.Text) {
            if (marcador.isNotBlank()) placeholder(marcador)
            value(valor)
            onInput { onValor(it.value) }
            style {
                width(100.percent); padding(10.px); borderRadius(8.px)
                property("border", "1px solid #cbd5e1"); fontSize(16.px)
                property("box-sizing", "border-box"); backgroundColor(Color.white)
            }
        }
    }
}

// Campo de fecha con calendario nativo del telefono/tablet.
@Composable
private fun ModalFecha(etiqueta: String, valorDdmm: String, onValor: (String) -> Unit) {
    Div({ style { marginBottom(10.px) } }) {
        ModalEtiqueta("$etiqueta (dd/MM/aaaa)")
        Input(InputType.Date) {
            value(isoDeDdmm(valorDdmm))
            onInput { onValor(ddmmDeIso(it.value)) }
            style {
                width(100.percent); padding(10.px); borderRadius(8.px)
                property("border", "1px solid #cbd5e1"); fontSize(16.px)
                property("box-sizing", "border-box"); backgroundColor(Color.white)
            }
        }
    }
}

@Composable
fun LockerModule(client: HttpClient, scope: CoroutineScope, canEdit: Boolean) {
    var lockers by remember { mutableStateOf(emptyList<Locker>()) }
    var docs by remember { mutableStateOf(emptyList<Map<String, String>>()) }
    var historial by remember { mutableStateOf(emptyList<LockerHistoryRecord>()) }
    var historialDe by remember { mutableStateOf(0) }          // numero de casillero abierto (0 = ninguno)
    var historialEmpleado by remember { mutableStateOf("") }   // busqueda global por empleado
    var historialGlobal by remember { mutableStateOf(false) }
    var filtro by remember { mutableStateOf("") }
    var busqueda by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var cargando by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var r_inicio by remember { mutableStateOf(js("new Date().toISOString().slice(0,10)").toString()) }
    var r_fin by remember { mutableStateOf(js("new Date().toISOString().slice(0,10)").toString()) }
    var retiradosCount by remember { mutableStateOf(-1) }

    // Edicion en linea de un casillero
    var asignandoA by remember { mutableStateOf(0) }
    var f_empId by remember { mutableStateOf("") }
    var f_nombre by remember { mutableStateOf("") }
    var f_candado by remember { mutableStateOf("") }
    // Edicion de titular vigente (nombre / N° empleado / fecha de entrega de locker)
    var editandoA by remember { mutableStateOf(0) }
    var e_empId by remember { mutableStateOf("") }
    var e_nombre by remember { mutableStateOf("") }
    var e_fecha by remember { mutableStateOf("") }
    var f_llave by remember { mutableStateOf("Si") }
    var llaveDe by remember { mutableStateOf(0) }
    var f_prestamo by remember { mutableStateOf("") }
    var f_devolucion by remember { mutableStateOf("") }
    var k_llave by remember { mutableStateOf("Si") }
    var panelMsg by remember { mutableStateOf("") }
    // En telefono la tabla de 9 columnas obliga a desplazarse de lado para
    // llegar a los botones. En pantalla angosta se muestran solo las columnas
    // esenciales y las acciones quedan a la vista.
    var esAngosto by remember { mutableStateOf(window.innerWidth < 1000) }
    DisposableEffect(Unit) {
        val onResize: (org.w3c.dom.events.Event) -> Unit = { esAngosto = window.innerWidth < 1000 }
        window.addEventListener("resize", onResize)
        onDispose { window.removeEventListener("resize", onResize) }
    }
    val colSpan = if (esAngosto) 5 else 9   // llave copia: Si / No
    var liberando by remember { mutableStateOf(0) }
    var f_motivo by remember { mutableStateOf("") }
    var nuevoNumero by remember { mutableStateOf("") }

    fun refresh() { refreshKey++ }

    LaunchedEffect(refreshKey) {
        try {
            lockers = client.get("$BACKEND_URL/api/v1/lockers").body()
            docs = client.get("$BACKEND_URL/api/v1/lockers/documentos").body()
            if (historialDe > 0) historial = client.get("$BACKEND_URL/api/v1/lockers/$historialDe/historial").body()
        } catch (e: Exception) { error = "No se pudo cargar: ${e.message}" }
    }

    LaunchedEffect(r_inicio, r_fin, refreshKey) {
        retiradosCount = -1
        if (r_inicio.isNotBlank() && r_fin.isNotBlank()) {
            try {
                val lista: List<LockerHistoryRecord> = client.get("$BACKEND_URL/api/v1/lockers/retirados?inicio=$r_inicio&fin=$r_fin").body()
                retiradosCount = lista.size
            } catch (e: Exception) { retiradosCount = -1 }
        }
    }

    val total = lockers.size
    val asignados = lockers.count { it.estado == "Asignado" }
    val libres = lockers.count { it.estado == "Libre" }
    val visibles = lockers.filter { l ->
        (filtro.isBlank() || l.estado == filtro) &&
        (busqueda.isBlank() || l.nombre.contains(busqueda, ignoreCase = true) ||
            l.employeeId.contains(busqueda, ignoreCase = true) || l.numero.toString() == busqueda.trim())
    }

    fun mostrarError(r: io.ktor.client.statement.HttpResponse, defecto: String) {
        scope.launch {
            error = try { r.body<Map<String, String>>()["message"] ?: defecto } catch (e: Exception) { defecto }
        }
    }

    Div {
        H1({ style { color(Color("#0f172a")) } }) { Text("Listado de Lockers") }
        P({ style { color(Color("#475569")) } }) {
            Text("Control de casilleros de empleados para EHS y RH. Aunque un casillero se libere, la bitácora conserva a todas las personas a quienes les ha pertenecido.")
        }
        if (error.isNotBlank()) P({ style { color(Color("#b91c1c")) } }) { Text(error) }
        if (notice.isNotBlank()) P({ style { color(Color("#047857")) } }) { Text(notice) }

        // ===================== RESUMEN =====================
        Div({ style { display(DisplayStyle.Flex); gap(12.px); marginBottom(16.px); flexWrap(FlexWrap.Wrap) } }) {
            listOf(Triple("Total", total, "#0f172a"), Triple("Asignados", asignados, "#b45309"), Triple("Lockers disponibles", libres, "#047857")).forEach { (t, n, c) ->
                Div({ style { padding(14.px, 22.px); backgroundColor(Color.white); borderRadius(10.px); property("border", "1px solid #e2e8f0"); minWidth(150.px) } }) {
                    Div({ style { fontSize(12.px); color(Color("#64748b")) } }) { Text(t) }
                    Div({ style { fontSize(28.px); fontWeight("700"); color(Color(c)) } }) { Text(n.toString()) }
                }
            }
        }

        // ===================== LOCKERS RETIRADOS POR PERIODO =====================
        Div({ style { padding(16.px); backgroundColor(Color.white); borderRadius(10.px); property("border", "1px solid #e2e8f0"); marginBottom(16.px) } }) {
            H3({ style { margin(0.px, 0.px, 6.px, 0.px); color(Color("#0f172a")) } }) { Text("Descargar listado general de lockers") }
            P({ style { fontSize(13.px); color(Color("#64748b")); margin(0.px, 0.px, 10.px, 0.px) } }) {
                Text("Todos los casilleros con su estado y titular vigente (más el resumen de asignados y libres al final del Excel).")
            }
            Div({ style { display(DisplayStyle.Flex); gap(8.px); alignItems(AlignItems.Center); flexWrap(FlexWrap.Wrap) } }) {
                Button({
                    style { padding(6.px, 14.px); backgroundColor(Color("#16a34a")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); fontSize(13.px) }
                    onClick {
                        val opts = js("({})"); opts.headers = js("({})"); opts.headers.Authorization = "Bearer $apiAuthToken"
                        val fecha = js("new Date().toISOString().slice(0,10)")
                        window.asDynamic().fetch("$BACKEND_URL/api/v1/lockers/export/xlsx", opts)
                            .then { r: dynamic -> r.blob() }
                            .then { b: dynamic ->
                                val url = window.asDynamic().URL.createObjectURL(b) as String
                                val a = js("document.createElement('a')")
                                a.href = url
                                a.download = "listado_lockers_" + fecha + ".xlsx"
                                js("document.body.appendChild(a)")
                                a.click()
                                js("document.body.removeChild(a)")
                                window.setTimeout({ window.asDynamic().URL.revokeObjectURL(url) }, 3000)
                            }
                            .`catch` { e: dynamic -> scope.launch { error = "No se pudo descargar el Excel: " + (e.message ?: "error") } }
                    }
                }) { Text("Descargar Excel") }
                Button({
                    style { padding(6.px, 14.px); backgroundColor(Color("#475569")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); fontSize(13.px) }
                    onClick {
                        val opts = js("({})"); opts.headers = js("({})"); opts.headers.Authorization = "Bearer $apiAuthToken"
                        val fecha = js("new Date().toISOString().slice(0,10)")
                        window.asDynamic().fetch("$BACKEND_URL/api/v1/lockers/export/csv", opts)
                            .then { r: dynamic -> r.blob() }
                            .then { b: dynamic ->
                                val url = window.asDynamic().URL.createObjectURL(b) as String
                                val a = js("document.createElement('a')")
                                a.href = url
                                a.download = "listado_lockers_" + fecha + ".csv"
                                js("document.body.appendChild(a)")
                                a.click()
                                js("document.body.removeChild(a)")
                                window.setTimeout({ window.asDynamic().URL.revokeObjectURL(url) }, 3000)
                            }
                            .`catch` { e: dynamic -> scope.launch { error = "No se pudo descargar el CSV: " + (e.message ?: "error") } }
                    }
                }) { Text("Descargar CSV") }
            }
        }

        // ===================== RETIRADOS POR PERIODO =====================
        Div({ style { padding(16.px); backgroundColor(Color.white); borderRadius(10.px); property("border", "1px solid #e2e8f0"); marginBottom(16.px) } }) {
            H3({ style { margin(0.px, 0.px, 6.px, 0.px); color(Color("#0f172a")) } }) { Text("Lockers retirados por periodo") }
            P({ style { fontSize(13.px); color(Color("#64748b")); margin(0.px, 0.px, 10.px, 0.px) } }) {
                Text("Elige el rango con el calendario y descarga el listado de casilleros liberados en ese periodo, con el nombre de quien lo tenia.")
            }
            Div({ style { display(DisplayStyle.Flex); gap(8.px); alignItems(AlignItems.Center); flexWrap(FlexWrap.Wrap) } }) {
                Text("Del:")
                Input(InputType.Date) { value(r_inicio); onInput { r_inicio = it.value }; style { padding(6.px); borderRadius(6.px); property("border", "1px solid #cbd5e1") } }
                Text("al:")
                Input(InputType.Date) { value(r_fin); onInput { r_fin = it.value }; style { padding(6.px); borderRadius(6.px); property("border", "1px solid #cbd5e1") } }
                if (retiradosCount >= 0) Span({ style { fontSize(13.px); color(Color("#64748b")) } }) { Text("$retiradosCount liberados en el rango") }
                Button({
                    style { padding(6.px, 14.px); backgroundColor(Color("#2563eb")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); fontSize(13.px) }
                    onClick {
                        if (r_inicio.isNotBlank() && r_fin.isNotBlank()) {
                        val opts = js("({})"); opts.headers = js("({})"); opts.headers.Authorization = "Bearer $apiAuthToken"
                        window.asDynamic().fetch("$BACKEND_URL/api/v1/lockers/retirados/xlsx?inicio=$r_inicio&fin=$r_fin", opts)
                            .then { r: dynamic -> r.blob() }
                            .then { b: dynamic ->
                                val url = window.asDynamic().URL.createObjectURL(b) as String
                                val a = js("document.createElement('a')")
                                a.href = url
                                a.download = "lockers_retirados_" + r_inicio + "_a_" + r_fin + ".xlsx"
                                js("document.body.appendChild(a)")
                                a.click()
                                js("document.body.removeChild(a)")
                                window.setTimeout({ window.asDynamic().URL.revokeObjectURL(url) }, 3000)
                            }
                            .`catch` { e: dynamic -> scope.launch { error = "No se pudo descargar el listado: " + (e.message ?: "error") } }
                        }
                    }
                }) { Text("Descargar Excel") }
            }
        }

        // ===================== IMPORTAR / DRIVE =====================
        if (canEdit) {
            Div({ style { padding(16.px); backgroundColor(Color.white); borderRadius(10.px); property("border", "1px solid #e2e8f0"); marginBottom(16.px) } }) {
                H3({ style { margin(0.px, 0.px, 8.px, 0.px); color(Color("#0f172a")) } }) { Text("Importar listado maestro y guardar en Drive") }
                P({ style { fontSize(13.px); color(Color.gray); marginTop(0.px) } }) {
                    Text("Sube tu Excel (.xlsx/.xls). Se actualizan los casilleros y la bitácora (sin duplicar) y el archivo queda respaldado en Google Drive, carpeta Lockers/año.")
                }
                Input(InputType.File) {
                    attr("accept", ".xlsx,.xls")
                    onChange { ev ->
                        val file = ev.target.files?.item(0) ?: return@onChange
                        error = ""; notice = ""; cargando = true
                        scope.launch {
                            try {
                                val r = subirArchivoLockers("/api/v1/lockers/importar-archivo", file, emptyMap())
                                val driveTxt = when (r.drive.toString()) {
                                    "ok" -> "Respaldado en Drive (Lockers)."
                                    "no-configurado" -> "Google Drive no está conectado: no se guardó el respaldo."
                                    else -> "Importado, pero Drive no confirmó el respaldo."
                                }
                                notice = "Importación lista: ${r.asignados} asignados, ${r.liberados} liberados, ${r.creados} casilleros nuevos, ${r.sinCambio} sin cambios. $driveTxt"
                                refresh()
                            } catch (e: Exception) { error = "No se pudo importar: ${e.message}" }
                            finally { cargando = false }
                        }
                    }
                }
                if (cargando) Span({ style { marginLeft(10.px); color(Color("#2563eb")) } }) { Text("Procesando...") }

                H4({ style { margin(16.px, 0.px, 6.px, 0.px); color(Color("#0f172a")) } }) { Text("Subir otro documento a Drive") }
                Div({ style { display(DisplayStyle.Flex); alignItems(AlignItems.Center); gap(8.px) } }) {
                    Input(InputType.File) {
                        onChange { ev ->
                            val file = ev.target.files?.item(0) ?: return@onChange
                            error = ""; notice = ""; cargando = true
                            scope.launch {
                                try {
                                    val r = subirArchivoLockers("/api/v1/lockers/documentos", file, mapOf("titulo" to file.name))
                                    notice = "Documento guardado en Drive: ${r.folder}"
                                    refresh()
                                } catch (e: Exception) { error = "No se pudo subir: ${e.message}" }
                                finally { cargando = false }
                            }
                        }
                    }
                }
                if (docs.isNotEmpty()) {
                    Div({ style { marginTop(10.px); fontSize(13.px) } }) {
                        Div({ style { color(Color("#64748b")); marginBottom(4.px) } }) { Text("Documentos en Drive (${docs.size}):") }
                        docs.take(8).forEach { d ->
                            Div({ style { padding(2.px, 0.px) } }) {
                                A(href = "$BACKEND_URL/api/v1/ehs/documentos/${d["id"]}/descargar", {
                                    style { color(Color("#2563eb")) }
                                    onClick { ev ->
                                        ev.preventDefault()
                                        val opts = js("({})"); opts.headers = js("({})"); opts.headers.Authorization = "Bearer $apiAuthToken"
                                        window.asDynamic().fetch("$BACKEND_URL/api/v1/ehs/documentos/${d["id"]}/descargar", opts)
                                            .then { r: dynamic -> r.blob() }
                                            .then { b: dynamic -> window.open(window.asDynamic().URL.createObjectURL(b) as String, "_blank") }
                                    }
                                }) { Text(d["fileName"] ?: d["titulo"] ?: "documento") }
                                Span({ style { color(Color.gray) } }) { Text("  ·  ${d["fecha"] ?: ""}") }
                            }
                        }
                    }
                }
            }

            // Alta de casillero nuevo
            Div({ style { display(DisplayStyle.Flex); gap(8.px); alignItems(AlignItems.Center); marginBottom(12.px) } }) {
                Input(InputType.Number) { placeholder("N° casillero nuevo"); value(nuevoNumero); onInput { nuevoNumero = it.value.toString() }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(150.px) } }
                Button({
                    style { padding(8.px, 14.px); backgroundColor(Color("#0f766e")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer") }
                    onClick {
                        val n = nuevoNumero.toIntOrNull()
                        if (n == null) { error = "Escribe un número de casillero válido."; return@onClick }
                        error = ""; notice = ""
                        scope.launch {
                            try {
                                val r = client.post("$BACKEND_URL/api/v1/lockers/$n")
                                if (r.status.value in 200..299) { notice = "Casillero $n agregado."; nuevoNumero = ""; refresh() }
                                else mostrarError(r, "No se pudo agregar el casillero")
                            } catch (e: Exception) { error = "Error: ${e.message}" }
                        }
                    }
                }) { Text("+ Agregar casillero") }
            }
        }

        // ===================== FILTROS =====================
        Div({ style { display(DisplayStyle.Flex); gap(8.px); marginBottom(10.px); alignItems(AlignItems.Center); flexWrap(FlexWrap.Wrap) } }) {
            Input(InputType.Text) { placeholder("Buscar por nombre, N° empleado o casillero"); value(busqueda); onInput { busqueda = it.value }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(300.px) } }
            Select({
                style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1") }
                onChange { filtro = it.value ?: "" }
            }) {
                Option("") { Text("Todos") }
                Option("Asignado") { Text("Asignados") }
                Option("Libre") { Text("Libres") }
            }
            Span({ style { color(Color.gray); fontSize(13.px) } }) { Text("${visibles.size} de $total") }
            Button({
                style { padding(7.px, 12.px); backgroundColor(Color("#475569")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer") }
                onClick { historialGlobal = !historialGlobal; historialDe = 0
                    if (historialGlobal) scope.launch {
                        try { historial = client.get("$BACKEND_URL/api/v1/lockers/historial").body() } catch (e: Exception) { error = "Error: ${e.message}" }
                    }
                }
            }) { Text(if (historialGlobal) "Ocultar bitácora global" else "Ver bitácora global") }
        }

        // ===================== TABLA =====================
        Div({ style { width(100.percent); overflowX("auto"); property("-webkit-overflow-scrolling", "touch") } }) {
        Table({ style { width(100.percent); minWidth(if (esAngosto) 480.px else 980.px); property("border-collapse", "collapse"); backgroundColor(Color.white); borderRadius(8.px); property("border", "1px solid #e2e8f0") } }) {
            Thead {
                Tr({ style { property("border-bottom", "2px solid #e2e8f0"); textAlign("left") } }) {
                    val columnas = if (esAngosto) {
                        listOf("N°", "Empleado", "Llave", "Estado", "Acciones")
                    } else {
                        listOf("N°", "N° Empleado", "Nombre completo", "Entrega de locker", "Llave copia", "Préstamo llave", "Devolución llave", "Estado", "")
                    }
                    columnas.forEach {
                        Th({ style { padding(8.px, 10.px); fontSize(12.px); color(Color("#64748b")) } }) { Text(it) }
                    }
                }
            }
            Tbody {
                visibles.forEach { l ->
                    val ocupado = l.estado == "Asignado"
                    // Igual que el Excel original: sin llave copia se resalta en rojo.
                    val resaltar = ocupado && l.llaveCopia == "No"
                    Tr({ style { property("border-bottom", "1px solid #f1f5f9"); if (resaltar) backgroundColor(Color("#fee2e2")) } }) {
                        Td({ style { padding(8.px, 10.px); fontWeight("700") } }) { Text(l.numero.toString()) }
                        if (!esAngosto) {
                            Td({ style { padding(8.px, 10.px) } }) { Text(l.employeeId.ifBlank { "-" }) }
                        }
                        Td({ style { padding(8.px, 10.px) } }) { Text(if (ocupado) l.nombre else "—") }
                        if (!esAngosto) {
                            Td({ style { padding(8.px, 10.px); fontSize(13.px) } }) { Text(l.fechaCandado.ifBlank { "-" }) }
                        }
                        Td({ style { padding(8.px, 10.px) } }) { Text(if (ocupado) l.llaveCopia else "-") }
                        if (!esAngosto) {
                            Td({ style { padding(8.px, 10.px); fontSize(13.px) } }) { Text(l.fechaPrestamoLlave.ifBlank { "-" }) }
                            Td({ style { padding(8.px, 10.px); fontSize(13.px) } }) { Text(l.fechaDevolucionLlave.ifBlank { "-" }) }
                        }
                        Td({ style { padding(8.px, 10.px) } }) {
                            Span({ style { backgroundColor(Color(if (ocupado) "#b45309" else "#047857")); color(Color.white); padding(2.px, 8.px); borderRadius(10.px); fontSize(11.px) } }) {
                                Text(if (ocupado) "Asignado" else "Libre")
                            }
                        }
                        Td({ style { padding(8.px, 10.px); property("white-space", "nowrap") } }) {
                            Button({
                                style { padding(4.px, 10.px); backgroundColor(Color("#e2e8f0")); color(Color("#0f172a")); property("border", "none"); borderRadius(6.px); cursor("pointer"); marginRight(4.px) }
                                onClick {
                                    historialGlobal = false
                                    if (historialDe == l.numero) { historialDe = 0 } else {
                                        historialDe = l.numero
                                        scope.launch {
                                            try { historial = client.get("$BACKEND_URL/api/v1/lockers/${l.numero}/historial").body() }
                                            catch (e: Exception) { error = "Error: ${e.message}" }
                                        }
                                    }
                                }
                            }) { Text("Historial") }
                            if (canEdit) {
                                Button({
                                    style { padding(4.px, 10.px); backgroundColor(Color("#2563eb")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); marginRight(4.px) }
                                    onClick { asignandoA = if (asignandoA == l.numero) 0 else l.numero; liberando = 0; llaveDe = 0; editandoA = 0
                                        f_empId = ""; f_nombre = ""; f_candado = ""; f_llave = "Si"; panelMsg = "" }
                                }) { Text(if (ocupado) "Reasignar" else "Asignar") }
                                if (ocupado) {
                                    Button({
                                        style { padding(4.px, 10.px); backgroundColor(Color("#0891b2")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); marginRight(4.px) }
                                        onClick { editandoA = if (editandoA == l.numero) 0 else l.numero; asignandoA = 0; liberando = 0; llaveDe = 0
                                            e_empId = l.employeeId; e_nombre = l.nombre; e_fecha = l.fechaCandado }
                                    }) { Text("Editar") }
                                    Button({
                                        style { padding(4.px, 10.px); backgroundColor(Color("#7c3aed")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); marginRight(4.px) }
                                        onClick { llaveDe = if (llaveDe == l.numero) 0 else l.numero; asignandoA = 0; liberando = 0; editandoA = 0; panelMsg = ""
                                            f_prestamo = l.fechaPrestamoLlave; f_devolucion = l.fechaDevolucionLlave; k_llave = l.llaveCopia.ifBlank { "Si" } }
                                    }) { Text("Llave") }
                                    Button({
                                        style { padding(4.px, 10.px); backgroundColor(Color("#dc2626")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer") }
                                        onClick { liberando = if (liberando == l.numero) 0 else l.numero; asignandoA = 0; llaveDe = 0; editandoA = 0; f_motivo = "" }
                                    }) { Text("Liberar") }
                                }
                            }
                        }
                    }

                    // ---------- formularios en linea ----------
                    if (editandoA == l.numero) {
                        Tr { Td({ attr("colspan", colSpan.toString()); style { padding(12.px); backgroundColor(Color("#ecfeff")) } }) {
                            P({ style { margin(0.px, 0.px, 8.px, 0.px); fontSize(13.px); color(Color("#0e7490")) } }) {
                                Text("Edita los datos del titular vigente del casillero ${l.numero} (sin abrir bitácora nueva).")
                            }
                            Div({ style { display(DisplayStyle.Flex); gap(8.px); flexWrap(FlexWrap.Wrap) } }) {
                                Input(InputType.Text) { placeholder("N° empleado"); value(e_empId); onInput { e_empId = it.value }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(120.px) } }
                                Input(InputType.Text) { placeholder("Nombre completo"); value(e_nombre); onInput { e_nombre = it.value }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(240.px) } }
                                Input(InputType.Text) { placeholder("Entrega de locker (dd/MM/aaaa)"); value(e_fecha); onInput { e_fecha = it.value }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(190.px) } }
                                Button({
                                    style { padding(8.px, 16.px); backgroundColor(Color("#0891b2")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); fontWeight("600") }
                                    onClick {
                                        error = ""; notice = ""
                                        if (e_empId.isBlank() && e_nombre.isBlank()) { error = "El nombre y el N° de empleado no pueden quedar vacíos."; return@onClick }
                                        if (e_fecha.isNotBlank() && !fechaOk(e_fecha.trim())) { error = "La fecha de entrega de locker debe ser dd/MM/aaaa."; return@onClick }
                                        scope.launch {
                                            try {
                                                val r = client.put("$BACKEND_URL/api/v1/lockers/${l.numero}/editar") {
                                                    contentType(ContentType.Application.Json)
                                                    setBody(mapOf("employeeId" to e_empId.trim(), "nombre" to e_nombre.trim(), "fechaCandado" to e_fecha.trim()))
                                                }
                                                if (r.status.value in 200..299) { notice = "Casillero ${l.numero} actualizado."; editandoA = 0; refresh() }
                                                else mostrarError(r, "No se pudo editar el casillero")
                                            } catch (e: Exception) { error = "Error: ${e.message}" }
                                        }
                                    }
                                }) { Text("Guardar") }
                                Button({
                                    style { padding(8.px, 16.px); backgroundColor(Color("#e2e8f0")); color(Color("#0f172a")); property("border", "1px solid #cbd5e1"); borderRadius(6.px); cursor("pointer") }
                                    onClick { editandoA = 0 }
                                }) { Text("Cancelar") }
                            }
                        } }
                    }
                    if (asignandoA == l.numero) {
                        Tr { Td({ attr("colspan", colSpan.toString()); style { padding(0.px) } }) {
                            LockerModal(
                                "Asignar casillero ${l.numero}",
                                if (ocupado) "Al guardar, ${l.nombre} queda en la bitácora como anterior titular." else "Captura el nuevo titular del casillero.",
                                { asignandoA = 0 }
                            ) {
                                ModalCampo("N° empleado (opcional)", f_empId, { f_empId = it }, "Ej. 1123")
                                ModalCampo("Nombre completo *", f_nombre, { f_nombre = it }, "Nombre y apellidos")
                                ModalFecha("Entrega de locker", f_candado, { f_candado = it })
                                Div({ style { marginBottom(10.px) } }) {
                                    ModalEtiqueta("Llave copia (¿tiene llave del locker?)")
                                    Select({
                                        style {
                                            width(100.percent); padding(10.px); borderRadius(8.px)
                                            property("border", "1px solid #cbd5e1"); fontSize(16.px)
                                            property("box-sizing", "border-box")
                                        }
                                        onChange { f_llave = it.value ?: "Si" }
                                    }) {
                                        Option("Si", { if (f_llave == "Si") attr("selected", "selected") }) { Text("Sí, tiene llave") }
                                        Option("No", { if (f_llave == "No") attr("selected", "selected") }) { Text("No tiene llave") }
                                    }
                                }
                                if (panelMsg.isNotBlank()) {
                                    P({ style { margin(0.px, 0.px, 10.px, 0.px); fontSize(13.px); color(Color("#b91c1c")); fontWeight("600") } }) { Text(panelMsg) }
                                }
                                Button({
                                    style {
                                        width(100.percent); padding(12.px); backgroundColor(Color("#2563eb")); color(Color.white)
                                        property("border", "none"); borderRadius(8.px); cursor("pointer"); fontWeight("700"); fontSize(15.px)
                                    }
                                    onClick {
                                        panelMsg = ""
                                        if (f_nombre.isBlank()) { panelMsg = "El nombre es obligatorio."; return@onClick }
                                        if (!fechaOk(f_candado.trim())) { panelMsg = "La fecha debe ser dd/mm/aaaa."; return@onClick }
                                        scope.launch {
                                            try {
                                                val r = client.put("$BACKEND_URL/api/v1/lockers/${l.numero}/asignar") {
                                                    contentType(ContentType.Application.Json)
                                                    setBody(LockerAssignRequest(employeeId = f_empId.trim(), nombre = f_nombre.trim(), fechaCandado = f_candado.trim(), llaveCopia = f_llave))
                                                }
                                                if (r.status.value in 200..299) {
                                                    notice = "Casillero ${l.numero} asignado a ${f_nombre.trim()}."
                                                    panelMsg = ""; asignandoA = 0; refresh()
                                                } else {
                                                    panelMsg = "No se pudo asignar (error ${r.status.value})."
                                                }
                                            } catch (e: Exception) { panelMsg = "Error de conexión: ${e.message}" }
                                        }
                                    }
                                }) { Text("Guardar asignación") }
                            }
                        } }
                    }
                    if (llaveDe == l.numero) {
                        Tr { Td({ attr("colspan", colSpan.toString()); style { padding(0.px) } }) {
                            LockerModal(
                                "Llave del casillero ${l.numero}",
                                if (l.nombre.isNotBlank()) "Titular: ${l.nombre}" else "",
                                { llaveDe = 0 }
                            ) {
                                Div({ style { marginBottom(10.px) } }) {
                                    ModalEtiqueta("¿Tiene llave del locker?")
                                    Select({
                                        style {
                                            width(100.percent); padding(10.px); borderRadius(8.px)
                                            property("border", "1px solid #cbd5e1"); fontSize(16.px)
                                            property("box-sizing", "border-box")
                                        }
                                        onChange { k_llave = it.value ?: "Si" }
                                    }) {
                                        Option("Si", { if (k_llave == "Si") attr("selected", "selected") }) { Text("Sí, tiene llave") }
                                        Option("No", { if (k_llave == "No") attr("selected", "selected") }) { Text("No tiene llave") }
                                    }
                                }
                                ModalFecha("Préstamo de llave", f_prestamo, { f_prestamo = it })
                                ModalFecha("Devolución de llave", f_devolucion, { f_devolucion = it })
                                if (panelMsg.isNotBlank()) {
                                    P({ style { margin(0.px, 0.px, 10.px, 0.px); fontSize(13.px); color(Color("#b91c1c")); fontWeight("600") } }) { Text(panelMsg) }
                                }
                                Button({
                                    style {
                                        width(100.percent); padding(12.px); backgroundColor(Color("#7c3aed")); color(Color.white)
                                        property("border", "none"); borderRadius(8.px); cursor("pointer"); fontWeight("700"); fontSize(15.px)
                                    }
                                    onClick {
                                        panelMsg = ""
                                        if (!fechaOk(f_prestamo.trim()) || !fechaOk(f_devolucion.trim())) { panelMsg = "Revisa las fechas."; return@onClick }
                                        scope.launch {
                                            try {
                                                val r = client.put("$BACKEND_URL/api/v1/lockers/${l.numero}/llave") {
                                                    contentType(ContentType.Application.Json)
                                                    setBody(LockerKeyRequest(fechaPrestamoLlave = f_prestamo.trim(), fechaDevolucionLlave = f_devolucion.trim(), llaveCopia = k_llave))
                                                }
                                                if (r.status.value in 200..299) {
                                                    notice = "Llave del casillero ${l.numero} actualizada."
                                                    panelMsg = ""; llaveDe = 0; refresh()
                                                } else {
                                                    panelMsg = "No se pudo actualizar (error ${r.status.value})."
                                                }
                                            } catch (e: Exception) { panelMsg = "Error de conexión: ${e.message}" }
                                        }
                                    }
                                }) { Text("Guardar llave") }
                            }
                        } }
                    }
                    if (liberando == l.numero) {
                        Tr { Td({ attr("colspan", colSpan.toString()); style { padding(12.px); backgroundColor(Color("#fef2f2")) } }) {
                            P({ style { margin(0.px, 0.px, 8.px, 0.px); fontSize(13.px); color(Color("#991b1b")) } }) {
                                Text("${l.nombre} quedará en la bitácora como anterior titular del casillero ${l.numero}. El registro NO se borra.")
                            }
                            Div({ style { display(DisplayStyle.Flex); gap(8.px) } }) {
                                Input(InputType.Text) { placeholder("Motivo (baja, cambio, devolución...)"); value(f_motivo); onInput { f_motivo = it.value }; style { padding(8.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(320.px) } }
                                Button({
                                    style { padding(8.px, 16.px); backgroundColor(Color("#dc2626")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer"); fontWeight("600") }
                                    onClick {
                                        error = ""; notice = ""
                                        scope.launch {
                                            try {
                                                val r = client.put("$BACKEND_URL/api/v1/lockers/${l.numero}/liberar") {
                                                    contentType(ContentType.Application.Json)
                                                    setBody(LockerReleaseRequest(motivo = f_motivo.trim()))
                                                }
                                                if (r.status.value in 200..299) { notice = "Casillero ${l.numero} liberado."; liberando = 0; refresh() }
                                                else mostrarError(r, "No se pudo liberar")
                                            } catch (e: Exception) { error = "Error: ${e.message}" }
                                        }
                                    }
                                }) { Text("Confirmar liberación") }
                            }
                        } }
                    }
                }
            }
        }
        }

        // ===================== BITACORA =====================
        if (historialDe > 0 || historialGlobal) {
            Div({ style { marginTop(20.px); padding(16.px); backgroundColor(Color.white); borderRadius(10.px); property("border", "1px solid #e2e8f0") } }) {
                H3({ style { margin(0.px, 0.px, 6.px, 0.px); color(Color("#0f172a")) } }) {
                    Text(if (historialGlobal) "Bitácora global de lockers" else "Bitácora del casillero $historialDe")
                }
                P({ style { fontSize(13.px); color(Color.gray); marginTop(0.px) } }) {
                    Text("Todas las personas a quienes les ha pertenecido. Las filas sin fecha de fin son la asignación vigente.")
                }
                if (historialGlobal) {
                    Div({ style { display(DisplayStyle.Flex); gap(8.px); marginBottom(8.px) } }) {
                        Input(InputType.Text) { placeholder("Filtrar por N° de empleado"); value(historialEmpleado); onInput { historialEmpleado = it.value }; style { padding(7.px); borderRadius(6.px); property("border", "1px solid #cbd5e1"); width(200.px) } }
                        Button({
                            style { padding(7.px, 12.px); backgroundColor(Color("#2563eb")); color(Color.white); property("border", "none"); borderRadius(6.px); cursor("pointer") }
                            onClick { scope.launch {
                                try {
                                    historial = client.get("$BACKEND_URL/api/v1/lockers/historial") {
                                        if (historialEmpleado.isNotBlank()) parameter("empleado", historialEmpleado.trim())
                                    }.body()
                                } catch (e: Exception) { error = "Error: ${e.message}" }
                            } }
                        }) { Text("Buscar") }
                    }
                }
                if (historial.isEmpty()) {
                    P({ style { color(Color.gray) } }) { Text("Sin registros en la bitácora.") }
                } else {
                    Table({ style { width(100.percent); property("border-collapse", "collapse") } }) {
                        Thead {
                            Tr({ style { property("border-bottom", "2px solid #e2e8f0"); textAlign("left") } }) {
                                (if (historialGlobal) listOf("Casillero") else emptyList<String>()).plus(listOf("N° Empleado", "Nombre", "Entrega de locker", "Llave copia", "Inicio", "Fin", "Motivo", "Registró")).forEach {
                                    Th({ style { padding(6.px, 8.px); fontSize(12.px); color(Color("#64748b")) } }) { Text(it) }
                                }
                            }
                        }
                        Tbody {
                            historial.forEach { h ->
                                Tr({ style { property("border-bottom", "1px solid #f1f5f9"); if (h.fechaFin.isBlank()) backgroundColor(Color("#f0fdf4")) } }) {
                                    if (historialGlobal) Td({ style { padding(6.px, 8.px); fontWeight("700") } }) { Text(h.numero.toString()) }
                                    Td({ style { padding(6.px, 8.px) } }) { Text(h.employeeId.ifBlank { "-" }) }
                                    Td({ style { padding(6.px, 8.px) } }) { Text(h.nombre) }
                                    Td({ style { padding(6.px, 8.px); fontSize(13.px) } }) { Text(h.fechaCandado.ifBlank { "-" }) }
                                    Td({ style { padding(6.px, 8.px) } }) { Text(h.llaveCopia.ifBlank { "-" }) }
                                    Td({ style { padding(6.px, 8.px); fontSize(13.px) } }) { Text(h.fechaInicio.ifBlank { "-" }) }
                                    Td({ style { padding(6.px, 8.px); fontSize(13.px) } }) { Text(if (h.fechaFin.isBlank()) "Vigente" else h.fechaFin) }
                                    Td({ style { padding(6.px, 8.px); fontSize(13.px) } }) { Text(h.motivoFin.ifBlank { "-" }) }
                                    Td({ style { padding(6.px, 8.px); fontSize(12.px); color(Color.gray) } }) { Text(h.registradoPor.ifBlank { "-" }) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
