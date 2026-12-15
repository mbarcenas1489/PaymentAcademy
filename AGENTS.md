# Payment Academy: contexto para agentes

Este archivo es la fuente de contexto técnico para cualquier IA o agente que trabaje en el repositorio. Léelo completo antes de modificar código, base de datos o sincronización.

## Objetivo del producto

Payment Academy es una aplicación Android para academias deportivas y gimnasios. Permite autenticar administradores, registrar miembros, registrar y consultar pagos, controlar su vigencia y compartir comprobantes como imágenes por WhatsApp.

La aplicación es multi-organización y offline-first. Supabase es la fuente remota de verdad, pero las pantallas leen principalmente desde SQLite para seguir funcionando sin conexión. La separación por `organization_id` es un requisito de seguridad, no una preferencia de implementación.

## Estado funcional actual

- Inicio y restauración de sesión con Supabase Auth usando correo y contraseña.
- Una organización se crea automáticamente para cada usuario nuevo mediante el trigger `handle_new_user`.
- Roles remotos: `owner`, `admin` y `staff`.
- Listado y registro de miembros.
- Dashboard con total pagado en el mes, resumen por miembro y movimientos por rango de fechas.
- Historial general o filtrado por miembro.
- Creación y edición de pagos mediante un formulario de pasos.
- Eliminación local con borrado lógico y sincronización posterior.
- Validación local y remota para impedir vigencias de pagos superpuestas.
- Sincronización offline con WorkManager.
- Estado global de sincronización con acciones para reintentar.
- Auditoría de solo lectura entre identificadores locales y remotos.
- Protección de cambios pendientes antes de cerrar sesión o cambiar de cuenta.
- Acciones de pagos adaptadas al rol de la organización.
- Generación de comprobantes PNG al guardar un pago.
- Regeneración de comprobantes de pagos existentes desde el menú de tres puntos.
- Envío directo a WhatsApp, WhatsApp Business o, como respaldo, el selector del sistema.
- Temas claro y oscuro mediante recursos Android.
- Pagos parciales (abonos) calculados automáticamente: si el monto es menor a la tarifa mensual, el saldo pendiente se calcula solo (sin Switch). Las tarjetas muestran "Debe: X" y "Abonado: X de Y", y existe la acción **Registrar abono** (menú de la tarjeta y botón "Abonar" en el resumen) que actualiza el pago y permite compartir el comprobante.
- Soporte bimoneda: Córdobas (`NIO`, `C$`) y Dólares (`USD`, `$`). El dashboard muestra los totales del mes y de movimientos desglosados por moneda.
- Tarifa mensual global leída de la tabla remota `AppConfiguration` (`SettingName = 'PlaymentSetting'`) y cacheada en SQLite.
- Tarifa personalizada por miembro (`MemberConfiguration`): se asigna al registrar un miembro o con el botón "Tarifa" de la lista de miembros; tiene prioridad sobre la tarifa global. El formulario de pago muestra "Tarifa Miembro" o "Tarifa Global".
- Edición de miembros (nombre, documento, estado activo/congelado/inactivo, teléfono, correo, notas) desde la lista de miembros y desde la tarjeta de resumen del dashboard.
- Eliminación lógica (`IsDelete`) de miembros y pagos; eliminar un miembro marca también sus pagos en cascada lógica. Diálogo de confirmación "Eliminar Miembro".
- Ventas por concepto (productos y servicios como Clase privada, Short, Camisa, GI): catálogo de conceptos (`concepts`) con precios por defecto opcionales en C$ y $. Cada organización administra su propio catálogo; no se crean conceptos automáticamente y, por ahora, un administrador debe registrar manualmente **Mensualidad**, **Matrícula** y los demás conceptos aplicables. `concepts.system_code` clasifica los conceptos base, las ventas pueden pertenecer a miembros o a "Cliente general" (`members.is_generic`), y admiten cantidad, precio unitario editable, abonos (`pending_amount`) sin vigencia (`valid_from`/`valid_until` nulos) y comprobante PNG adaptado sin afectar el vencimiento de mensualidades.

## Stack y configuración

- Kotlin y vistas XML tradicionales; no usa Jetpack Compose.
- Patrón aproximado MVVM con `Activity`, `ViewModel`, `StateFlow` y repositorios.
- Android Gradle Plugin 9.4.1.
- `minSdk 27`, `targetSdk 37`, `compileSdk 37`.
- Java 11.
- View Binding activado.
- Supabase Kotlin 3.8.0: Auth y PostgREST.
- WorkManager 2.9.0.
- SQLite mediante `SQLiteOpenHelper`; Room está declarado como dependencia, pero no se utiliza.
- JUnit 4 para pruebas unitarias.

Las credenciales se cargan desde `local.properties`:

```properties
SUPABASE_URL=https://...
SUPABASE_PUBLISHABLE_KEY=...
```

`local.properties` no debe versionarse. Nunca colocar una clave `service_role` dentro de la app Android.

## Mapa del código

### Pantallas

- `MainActivity.kt`: login, restauración de sesión, dashboard, pestañas Resumen/Movimientos, filtro de fechas, edición/eliminación/compartir pagos y cierre de sesión.
- `MembersActivity.kt`: listado de miembros con chip "Tarifa personalizada"/"Tarifa general" y botones Tarifa, Editar y Eliminar; acceso al registro.
- `RegisterMemberActivity.kt`: formulario para crear miembros, con switch de tarifa personalizada (C$ / $) prellenada con la tarifa global.
- `PaymentsActivity.kt`: listado general o historial de un miembro; permite crear, editar, eliminar y compartir pagos.
- `PaymentFormActivity.kt`: formulario de pago por pasos con el selector de concepto (`concepts`) al inicio del paso de detalles. Si NO es Mensualidad omite el paso de Vigencia. Tras guardar muestra la opción de enviar el comprobante.
- `ConceptsActivity.kt`: catálogo de productos y servicios por organización (crear, editar, activar/desactivar y eliminar lógicamente).
- `ConceptSaleFormActivity.kt`: formulario directo para registrar o editar ventas por concepto (miembro o Cliente general, cantidad, precio unitario editable y abono inicial).
- `ConceptSalesActivity.kt`: historial de ventas por concepto filtrable por fechas y concepto, con registro de abonos y comprobantes.

### Capa UI

- `ui/PaymentViewModel.kt`: autenticación y carga del dashboard.
- `ui/PaymentsViewModel.kt`: historial de pagos y borrado.
- `ui/PaymentFormViewModel.kt`: validación y guardado de pagos.
- `ui/MembersViewModel.kt`: lista de miembros.
- `ui/RegisterMemberViewModel.kt`: validación y registro de miembros.
- `ui/ConceptsViewModel.kt`, `ui/ConceptSaleFormViewModel.kt` y `ui/ConceptSalesViewModel.kt`: gestión del catálogo y ventas por concepto.
- `ui/ConceptDialogs.kt`: diálogos de formulario y baja lógica de conceptos.
- `ui/*Adapter.kt`: adaptadores de RecyclerView.
- `ui/*Factories.kt`: creación manual de ViewModels con repositorios.

### Datos y dominio

- `data/remote/SupabaseProvider.kt`: cliente único de Supabase.
- `data/local/DatabaseHelper.kt`: SQLite `paymentacademy.db`, actualmente versión 7 (v3-v4: `pending_amount`, `currency`, `app_configuration`; v5: `members.is_deleted` y `member_configuration`; v6: `concepts`, `members.is_generic` y columnas `concept_id`, `quantity`, `unit_price`, `customer_name` en `payments`; v7: `concepts.system_code`).
- `data/repository/OrganizationScope.kt`: resuelve y persiste la organización asociada al usuario autenticado.
- `data/repository/SupabaseConceptRepository.kt`: catálogo de conceptos locales/remotos.
- `data/repository/SupabaseMemberRepository.kt`: miembros locales/remotos y resolución/reconciliación del `Cliente general` (`is_generic`).
- `data/repository/SupabasePaymentRepository.kt`: Auth, pagos, resúmenes y sincronización.
- `worker/SyncWorker.kt`: sincronización única en segundo plano.
- `domain/MemberRepository.kt` y `domain/PaymentRepository.kt`: contratos consumidos por los ViewModels.
- `data/model/*`: modelos serializables de miembros, pagos y resúmenes (`Member` y `PaymentSummary` incluyen `isDelete` mapeado a `"IsDelete"`; `MemberConfiguration.kt` define `MemberConfiguration` y `MemberTariffValue`).
- `domain/CurrencyFormatter.kt`: `formatCurrency`, `currencySymbol`, `normalizeCurrency` (`C$`/`$`).
- `domain/PaymentRepository.kt`: además de los contratos, define `PaymentSetting`, `PaymentDraft` (con `pendingAmount` y `currency`) e `InstallmentDraft`; expone `getPaymentSetting()` y `registerInstallment()`.
- `domain/MemberRepository.kt`: `NewMember` (con `customTariff`), `UpdateMemberRequest` y métodos `updateMember`, `deleteMember`, `getMemberTariffs`, `saveMemberTariff`, `deleteMemberTariff` (con implementación por defecto para no romper fakes de pruebas).
- `domain/ConceptRepository.kt`: `ConceptDraft` y contrato del catálogo de conceptos.
- `ui/MemberDialogs.kt`: diálogos reutilizables "Editar Miembro", "Tarifa del Miembro" y "Eliminar Miembro".

### Comprobantes

- `receipt/PaymentReceiptSharer.kt`: crea un bitmap de 1080 × 1350 con Canvas, lo escribe como PNG en `cacheDir/shared_receipts` y comparte un `content://` temporal. Formatea según la moneda y, si hay saldo pendiente, muestra "TOTAL ABONADO", "ABONO PARCIAL" (ámbar), "VALOR TOTAL DEL PERÍODO" y "SALDO PENDIENTE".
- `res/xml/file_paths.xml`: limita el `FileProvider` a la carpeta de comprobantes del caché.
- `AndroidManifest.xml`: declara el `FileProvider` no exportado.
- `res/menu/payment_card_actions.xml`: acciones Editar, Enviar comprobante y Eliminar.

## Flujo de datos y sincronización

### Organización activa

`OrganizationScope` obtiene el usuario desde la sesión Supabase y consulta su fila en `organization_members`. Guarda `user_id`, `organization_id` y `role` en SharedPreferences `organization_scope` y mantiene la membresía en memoria con protección mediante `Mutex`. Si una instalación anterior aún no tiene el rol almacenado y está sin conexión, conserva el acceso local por organización y asume temporalmente `staff` para no habilitar acciones privilegiadas.

Actualmente la app admite una sola organización activa. Si un usuario pertenece a varias organizaciones, se usa la primera membresía devuelta por Supabase; todavía no existe selector de organización.

Regla obligatoria: toda consulta, inserción, actualización, eliminación y sincronización local o remota debe incluir el `organization_id` activo. Nunca deducir la organización tomando el primer miembro o pago guardado localmente.

### SQLite

Tablas locales:

- `members`: incluye `organization_id`, `is_generic`, `sync_pending` e `is_deleted`.
- `concepts`: catálogo por organización (`id`, `organization_id`, `name`, `kind`, `system_code`, `default_price_nio`, `default_price_usd`, `is_active`, `sync_pending`, `is_deleted`). Puede estar vacío en una organización nueva hasta que un administrador registre manualmente sus conceptos; `Mensualidad` usa `monthly_fee` y `Matrícula` usa `enrollment`.
- `app_configuration`: caché de la configuración remota (`setting_name`, `value_json`).
- `member_configuration`: tarifa personalizada por miembro (`member_id`, `amount_month_cordoba`, `amount_month_dollar`, `sync_pending`, `is_deleted`).
- `payments`: incluye `organization_id`, `concept_id`, `quantity`, `unit_price`, `customer_name`, `pending_amount`, `currency`, `sync_pending` e `is_deleted`.

Hay índices por organización y por organización/miembro. Las tablas remotas de planes y suscripciones no tienen copia local ni interfaz completa en la app.

Las lecturas de pantalla se hacen desde SQLite. Los repositorios programan sincronización en segundo plano y devuelven los datos locales de la organización activa.

### Escrituras offline

- Un miembro nuevo se inserta localmente con `sync_pending = 1`, se intenta subir inmediatamente y se agenda WorkManager si falla o para confirmar sincronización.
- Un pago nuevo se inserta localmente con `sync_pending = 1` y se agenda WorkManager.
- Una edición de pago actualiza el registro local y marca `sync_pending = 1`.
- Una eliminación marca `is_deleted = 1` y `sync_pending = 1`; el worker envía un upsert con `"IsDelete" = true` a Supabase (ya no hay `DELETE` físico) y conserva la fila local oculta. Todas las consultas locales filtran `is_deleted = 0`.
- Eliminar un miembro marca `is_deleted = 1` en el miembro y en todos sus pagos (cascada lógica) con `sync_pending = 1`.
- Editar un miembro actualiza SQLite con `sync_pending = 1` y sube con upsert a `members`.
- Las tarifas por miembro se guardan en `member_configuration` con `sync_pending = 1` y se sincronizan con la tabla remota `MemberConfiguration` (upsert con conflicto en `MemberId,SettingName`); restablecer a tarifa global las elimina. Cuentan como cambios pendientes antes de cerrar sesión.
- Un abono (`registerInstallment`) suma al monto, reduce `pending_amount`, añade una línea de auditoría en `notes` y marca `sync_pending = 1`.
- El icono de nube en cada pago indica si todavía está pendiente de sincronización.

`SyncWorker` requiere red, utiliza trabajo único con el nombre `PaymentAcademySync` y política `KEEP`. Sincroniza en orden `concepts`, `members` y `payments` para respetar las claves foráneas. Si no existe sesión devuelve éxito sin tocar datos; ante errores devuelve `retry()`.

El botón **Verificar** ejecuta `auditSynchronization()`. Compara los IDs de miembros y pagos de la organización activa entre SQLite y Supabase. Distingue registros pendientes de registros que figuraban sincronizados y detecta faltantes en ambos sentidos. Esta auditoría es estrictamente de solo lectura: no debe convertirse en una reparación automática sin respaldo, revisión del reporte y autorización explícita.

### Inicio y cierre de sesión

Al iniciar sesión:

1. Se autentica con Supabase.
2. Se cancela cualquier worker anterior.
3. Se comprueba que no existan cambios locales pendientes de una sesión anterior.
4. Se limpia únicamente el contexto de organización; el caché SQLite sincronizado se conserva y permanece aislado por `organization_id`.
5. Se descargan miembros y pagos de la nueva organización.
6. Si la sincronización inicial falla, se agenda WorkManager.

Antes de cerrar sesión se cuentan los miembros y pagos pendientes. Si existen, la UI exige sincronizarlos y no ofrece una salida destructiva. El repositorio vuelve a validar la condición como defensa adicional. Solo cuando no quedan pendientes se cancela el worker, se cierra la sesión y se limpian SharedPreferences y SQLite.

Advertencia: cualquier registro que exista solamente en SQLite y continúe con `sync_pending = 1` puede perderse si el usuario cierra sesión o cambia de cuenta. Antes de cambiar esta lógica o indicar al usuario que cierre sesión, verificar que los iconos de sincronización estén completos. No introducir borrados adicionales del caché sin considerar datos pendientes.

## Modelo remoto y seguridad

Las migraciones viven en `supabase/migrations/` y deben aplicarse en orden:

1. `001_initial_schema.sql`: tipos, tablas, funciones, creación automática de organización, RLS y vistas iniciales.
2. `002_payment_type_and_validity.sql`: concepto y vigencia del pago.
3. `003_repair_payment_schema.sql`: reparación idempotente para instalaciones existentes.
4. `004_member_payment_summary.sql`: vista del último pago por miembro.
5. `005_prevent_overlapping_payments.sql`: trigger transaccional contra vigencias superpuestas.
6. `006_enforce_organization_isolation.sql`: reactiva y reconstruye las políticas RLS multi-organización.
7. `007_partial_payments.sql`: columnas `pending_amount` y `currency` en `payments`.
8. `008_app_configuration.sql`: tabla `AppConfiguration` con `PlaymentSetting`.
9. `009_concepts_and_sales.sql`: formaliza `"IsDelete"` y `"MemberConfiguration"`, crea `concepts`, `members.is_generic` ("Cliente general"), columnas de venta por concepto en `payments` (`concept_id`, `quantity`, `unit_price`, `customer_name`, vigencia opcional) y excluye conceptos de traslapes y vencimiento de miembros.
10. `010_default_payment_concepts.sql`: agrega `concepts.system_code` (`'monthly_fee'`, `'enrollment'` o nulo), elimina cualquier automatismo previo de creación, protege los conceptos base que el administrador registre manualmente y permite `concept_id` en pagos de Mensualidad con vigencia manteniendo sin vigencia el resto de conceptos.

Tablas remotas principales:

- `profiles`
- `organizations`
- `organization_members`
- `members`
- `membership_plans`
- `subscriptions`
- `payments`

`organization_members` relaciona usuarios con organizaciones y roles. Las tablas de negocio llevan `organization_id`. Los pagos también contienen `created_by` y claves foráneas compuestas que impiden asociar miembros, planes o suscripciones de organizaciones diferentes.

RLS debe permanecer activado. La app utiliza una clave publicable y depende de las políticas para la seguridad real. Los filtros Android son defensa adicional y evitan mezclar el caché, pero no sustituyen RLS.

Permisos previstos:

- Todos los miembros de una organización pueden leer sus datos.
- `owner`, `admin` y `staff` pueden registrar miembros y pagos.
- Solo `owner` y `admin` pueden editar o eliminar pagos remotamente.
- Solo `owner` y `admin` administran membresías y planes.

La interfaz consulta el rol de `organization_members`. Editar y Eliminar se ocultan para `staff`, el toque directo sobre una tarjeta no abre edición y el repositorio vuelve a comprobar el rol antes de modificar SQLite. RLS continúa siendo la protección definitiva.

Las vistas `payment_overview` y `member_payment_summary` existen en Supabase con `security_invoker = true`, pero la implementación Android actual arma los resúmenes desde SQLite; no asumir que las vistas se consumen en producción.

## Reglas de pagos

- `amount` debe ser mayor que cero.
- `currency` es `NIO` o `USD`. La tarifa esperada es: tarifa del miembro (`MemberConfiguration`) ≻ tarifa global (`AppConfiguration`) ≻ valores por defecto (750 C$ / 20 US$). Solo se usan por ahora las tarifas mensuales.
- Si `amount` < tarifa esperada, `pending_amount = tarifa − amount`; si no, `0`. Un abono debe cumplir `0 < abono <= pending_amount`.
- Los pagos con `is_deleted = 1` se ignoran en listados, totales, resúmenes y validación de traslapes.
- `paid_on`, `valid_from` y `valid_until` usan ISO `yyyy-MM-dd` internamente.
- `valid_until` no puede ser anterior a `valid_from`.
- No pueden existir períodos de vigencia superpuestos para el mismo miembro y organización.
- La validación de superposición existe en SQLite para respuesta rápida y en PostgreSQL mediante trigger para garantizar consistencia concurrente.
- Tipos soportados: `monthly_fee`, `enrollment`, `class_package`, `personal_training`, `other`, `concept`.
- Las ventas por concepto (`payment_type = 'concept'`, `concept_id` no nulo) no tienen vigencia (`valid_from` y `valid_until` nulos), no afectan el vencimiento ni traslapes de mensualidades del miembro, pero sí suman a los movimientos y totales del mes por moneda. Su saldo pendiente es `quantity * unit_price - amount`. Si se vende a `Cliente general` con saldo pendiente, `customer_name` es obligatorio.
- Métodos soportados: `cash`, `card`, `transfer`, `online`, `other`.
- Los importes se muestran con `CurrencyFormatter`: `C$ X` para `NIO` y `$ X` para `USD` (ya no se usa COP).

## Comprobantes y WhatsApp

El comprobante incluye miembro, documento cuando está disponible, monto, concepto, método, fecha de pago, vigencia, referencia opcional, número corto derivado del ID del pago y fecha/hora de generación. Se puede generar inmediatamente después de guardar o desde los tres puntos de un pago existente. El Canvas admite hasta dos líneas en valores extensos para evitar que nombres o referencias se salgan del diseño.

El envío prueba en este orden:

1. WhatsApp: `com.whatsapp`.
2. WhatsApp Business: `com.whatsapp.w4b`.
3. Selector genérico de Android.

No se solicitan permisos de almacenamiento. El archivo vive en caché, se comparte con `FLAG_GRANT_READ_URI_PERMISSION` y el generador elimina comprobantes anteriores antes de crear uno nuevo.

Si se agregan datos al comprobante, actualizar tanto `PaymentReceiptData` como la conversión desde `PaymentSummary` y el flujo posterior al guardado en `PaymentFormActivity`.

## Convenciones para cambios

- Conservar la arquitectura existente salvo que el cambio justifique una refactorización mayor.
- Usar View Binding y recursos de `strings.xml`, `colors.xml` y `dimens.xml`; evitar textos visibles hardcodeados nuevos.
- Mantener las fechas persistidas en formato ISO y localizar solamente al presentar.
- Mantener la defensa multi-organización en Supabase y SQLite.
- No modificar migraciones ya aplicadas para reparar producción; crear una nueva migración idempotente.
- No borrar ni recrear la base local durante un upgrade. `DatabaseHelper.onUpgrade` debe ser incremental.
- Respetar datos pendientes de sincronización.
- No añadir secretos al repositorio ni imprimir tokens en logs.
- Preservar cambios ajenos y archivos de IDE no relacionados.
- Para compartir archivos externos usar `FileProvider`; nunca rutas `file://`.

## Validación antes de entregar

Desde PowerShell en la raíz:

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
.\gradlew.bat lintDebug
git diff --check
```

APK de desarrollo:

`app/build/outputs/apk/debug/app-debug.apk`

Pruebas manuales mínimas para cambios de pagos o sincronización:

1. Iniciar sesión y confirmar que solo aparecen miembros/pagos de la organización activa.
2. Crear un miembro y un pago sin red; confirmar los indicadores pendientes.
3. Recuperar la red y verificar que ambos cambian a sincronizados.
4. Intentar crear vigencias superpuestas y confirmar que se rechazan.
5. Generar el comprobante al guardar y desde los tres puntos de un pago existente.
6. Probar WhatsApp normal, Business o el selector genérico.
7. Cerrar sesión únicamente después de sincronizar y verificar que el siguiente usuario no ve el caché anterior.
8. Ejecutar **Verificar** y confirmar que el reporte no modifica registros aunque encuentre diferencias.

## Limitaciones y deuda técnica conocida

- Solo hay una organización activa por sesión y no existe selector para usuarios multi-organización.
- Las tarifas quincenal y diaria (`AmountBiweek`, `AmountDay`) se leen pero aún no se usan.
- `MemberConfiguration` no tiene columna `organization_id` en la app; su aislamiento depende de RLS y del `member_id`.
- Faltan pruebas unitarias para tarifas por miembro, abonos y eliminación lógica.
- No existe interfaz completa para planes, suscripciones ni administración de usuarios/roles.
- El rol se aplica a pagos; todavía no existe una pantalla para administrar usuarios o cambiar roles.
- SQLite está implementado manualmente aunque Room figure en dependencias.
- WorkManager aparece dos veces en `app/build.gradle.kts`; es una duplicación inocua pendiente de limpieza.
- La cobertura automática es reducida: hay pruebas de validación de registro, pero faltan pruebas de repositorios, SQLite, sincronización, RLS y comprobantes.
- Si la sincronización inicial falla después del login, el dashboard puede aparecer vacío hasta que WorkManager termine y el usuario actualice la pantalla.
- Supabase CLI no está instalado ni enlazado en este workspace; las migraciones se aplican desde SQL Editor o desde un pipeline externo.

