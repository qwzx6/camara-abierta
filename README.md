# Cámara Abierta

Cámara de código abierto para teléfonos de gama baja (Android 8 o superior, pensada para 2 GB de RAM).
Sin internet, sin cuentas y sin telemetría: las fotos se procesan en el teléfono y se guardan solo en tu galería.

**Estado actual: Fase 1 terminada (v0.1.0).** Este repositorio avanza por fases; consulta la [hoja de ruta](#hoja-de-ruta).

| Fase | Contenido | Estado |
| --- | --- | --- |
| 1 | Bienvenida, cámara CameraX, ráfaga y guardado en galería | Hecha |
| 2 | Procesado en Rust (cargo-ndk, arm64 y armv7) por JNI: alinear, promediar, balance de blancos, contraste local y nitidez suave | Pendiente |
| 3 | IA local con LiteRT sobre una copia pequeña para aclarar fotos oscuras; original + mejorada con antes/después | Pendiente |

## Qué hace la fase 1

- **Bienvenida la primera vez** con el título «La IA vive en tu teléfono», el texto de privacidad, tres puntos con icono (sin internet, sin cuentas, código abierto), la casilla «No volver a mostrar» y el botón «Empezar». Se puede reabrir desde Ajustes → «Ver la bienvenida».
- **Cámara con CameraX**: vista previa a pantalla completa, botón de disparo grande, flash (si el teléfono lo tiene) y cambio de cámara delantera/trasera.
- **Ráfaga de 3 a 6 fotos según el teléfono**: se elige por memoria total, condición de «low RAM» y memoria libre en ese momento. Si hay muy poca memoria libre, la ráfaga baja.
- **Segundo plano de verdad**: la captura y el guardado corren en un hilo propio; la vista previa sigue activa y la interfaz solo muestra «Capturando X de Y».
- **Selección barata del fotograma más nítido** (varianza del laplaciano sobre una copia reducida) y guardado como **original** en `Pictures/CamaraAbierta`:
  - Android 10 o superior: MediaStore con `RELATIVE_PATH` e `IS_PENDING`, sin permisos de almacenamiento.
  - Android 8 y 9: archivo directo en `Pictures/CamaraAbierta` y escaneo para la galería.
- **Pantalla de resultado** con la foto guardada, su ruta, el número de fotos de la ráfaga y el tiempo total. La miniatura de la cámara reabre el último resultado.
- **Tiempos medidos por paso** en logcat con la etiqueta `CamaraAbierta` (ver [Cómo probar](#cómo-probar-la-fase-1)).
- **Si falta memoria no se cierra**: la ráfaga se acorta, la decodificación de la vista previa reduce resolución y reintenta con menos calidad si salta `OutOfMemoryError`, y un fallo de captura o guardado muestra un aviso en lugar de terminar la app.

En la fase 1 **solo se guarda el original**. La versión mejorada, la comparación antes/después y el objetivo de menos de 4 segundos por foto de 12 MP pertenecen a las fases 2 y 3.

## Privacidad

- La app **no declara el permiso `INTERNET`** ni ningún otro permiso de red en su manifiesto.
- En cada compilación, el workflow ejecuta [`scripts/check-apk-permissions.sh`](scripts/check-apk-permissions.sh) sobre el **APK final** (con `aapt2 dump permissions`) y **falla si aparece `INTERNET` o cualquier permiso de red**, aunque lo hubiera arrastrado una librería.
- `allowBackup="false"`: las preferencias locales no se copian a la nube.
- Permisos usados: `CAMERA` y, solo en Android 8 y 9 (`maxSdkVersion="28"`), `WRITE_EXTERNAL_STORAGE`.
- Sin analítica, sin cuentas, sin librerías de red en las dependencias.

## Cómo probar la fase 1

### 1. Descargar el APK

1. Entra en [Actions](https://github.com/qwzx6/camara-abierta/actions) y abre la última ejecución verde de «Android CI».
2. En **Artifacts** descarga `camara-abierta-apk`.
3. Descomprime el ZIP. Dentro está `camara-abierta.apk` (release firmado con la firma fija) o `camara-abierta-debug.apk` (si todavía no se han configurado los secrets de firma).

### 2. Instalarlo

- Con ADB: `adb install -r camara-abierta.apk`
- Sin cable: copia el APK al teléfono, ábrelo y acepta instalar apps desconocidas para tu gestor de archivos.

Si antes instalaste el APK debug y ahora instalas el release (o al contrario), desinstala primero: las firmas son distintas.

### 3. Recorrido de prueba

1. **Primer arranque**: aparece la bienvenida con el título, el texto, los tres puntos, la casilla y «Empezar». Pulsa «Empezar» sin marcar la casilla, cierra la app desde recientes y ábrela otra vez: la bienvenida debe volver a salir (es lo que significa «No volver a mostrar»).
2. Marca «No volver a mostrar» y pulsa «Empezar». Concede el permiso de cámara (en Android 8 y 9 también el de almacenamiento). Cierra y vuelve a abrir: ahora entra directo a la cámara.
3. En la cámara, pulsa el botón grande de disparo: verás «Capturando X de Y» mientras la vista previa sigue viva. Al terminar se abre la pantalla de resultado con la foto, `Pictures/CamaraAbierta/IMG_...jpg` y una línea como `Original · 4 fotos · 1,8 s`.
4. Vuelve con la flecha: la miniatura de la esquina inferior izquierda muestra la última foto y al tocarla reabre el resultado.
5. Abre la galería del teléfono: la foto debe estar en el álbum **CamaraAbierta**.
6. Engranaje → Ajustes → «Ver la bienvenida»: la bienvenida se reabre y «Empezar» te devuelve a Ajustes.
7. Prueba el flash y el cambio de cámara. En la cámara delantera el botón de flash se oculta.
8. Niega el permiso de cámara: debe aparecer una pantalla explicativa con «Permitir acceso» o «Abrir ajustes», nunca un cierre inesperado.

### 4. Ver los tiempos por paso

Con el teléfono conectado por ADB:

```bash
adb logcat -s CamaraAbierta
```

Cada foto deja líneas como:

```text
tiempos[rafaga] fotograma_0=312ms, fotograma_1=288ms, fotograma_2=295ms, seleccion=64ms, guardar=41ms, vista_previa=3ms total=1003ms fotogramas=3 archivo=IMG_20261226_101500.jpg
dispositivo: total=1.9GB libres=820MB lowRam=true memoryClass=128MB rafaga=3
```

### 5. Comprobar el APK final

El paso «Comprobar permisos y firma del APK final» del workflow muestra los permisos del APK y el certificado firmante. En local, con las build-tools de Android:

```bash
aapt2 dump permissions camara-abierta.apk
apksigner verify --print-certs camara-abierta.apk
```

No debe aparecer `android.permission.INTERNET` ni ningún permiso de red.

## Compilación con GitHub Actions

No hace falta Android Studio, NDK ni Rust en tu PC: el APK se compila en GitHub Actions.

- Workflow: [`.github/workflows/android.yml`](.github/workflows/android.yml)
  - JDK 17 (Temurin) y Gradle 8.9 con **caché** mediante `gradle/actions/setup-gradle`.
  - Si existen los secrets de firma: `assembleRelease` → `camara-abierta.apk`.
  - Si no existen: `assembleDebug` → `camara-abierta-debug.apk` (para poder probar la app antes de configurar la firma).
  - Comprueba permisos y firma del APK final con [`scripts/check-apk-permissions.sh`](scripts/check-apk-permissions.sh).
  - Sube el APK como artifact `camara-abierta-apk`.

### Firma fija (GitHub Secrets)

Los cuatro secrets del repositorio (Settings → Secrets and variables → Actions) son:

| Secret | Contenido |
| --- | --- |
| `KEYSTORE_BASE64` | Keystore PKCS12 codificado en base64 (una sola línea) |
| `KEYSTORE_PASSWORD` | Contraseña del keystore |
| `KEY_ALIAS` | Alias de la clave |
| `KEY_PASSWORD` | Contraseña de la clave |

El workflow decodifica el keystore en `$RUNNER_TEMP`, fuera del repositorio, y lo borra con la máquina efímera del runner. El keystore y las contraseñas **nunca** se guardan en el repositorio (`.gitignore` bloquea `*.keystore`, `*.jks`, `*.p12`, `*.pfx`, `keystore.properties`, etc.).

Guarda una copia de seguridad del keystore y sus contraseñas en un lugar seguro: si se pierden, las siguientes versiones no podrán firmarse con la misma clave.

Huella SHA-256 del certificado de la firma fija actual:

```text
CE:30:86:09:A2:B4:C7:41:93:28:8C:F6:EE:13:C0:B7:96:D1:C0:FF:CD:3F:1A:59:C6:BD:AB:71:9A:2D:59:15
```

El paso «Comprobar permisos y firma del APK final» imprime la huella del APK descargado; debe coincidir con esta.

### Compilar en local (opcional)

Solo si tienes JDK 17 y el SDK de Android:

```bash
./gradlew assembleDebug
```

## Estructura

```text
.github/workflows/android.yml         Compilación, comprobación del APK y artifact
app/src/main/AndroidManifest.xml      Permisos (sin INTERNET) y activities
app/src/main/java/com/qwzx6/camaraabierta/
  RouterActivity.kt                   Decide bienvenida o cámara al arrancar
  WelcomeActivity.kt                  Bienvenida (primera vez y desde Ajustes)
  CameraActivity.kt                   CameraX, ráfaga en segundo plano y estados de permisos
  ResultActivity.kt                   Resultado de la última foto
  SettingsActivity.kt                 Ajustes
  GallerySaver.kt                     Guardado en Pictures/CamaraAbierta (MediaStore / Android 8-9)
  DeviceProfile.kt                    Tamaño de la ráfaga según la memoria
  SharpnessSelector.kt                Selección del fotograma más nítido
  ImageDecode.kt                      Decodificación reducida con reintento si falta memoria
  StepTimer.kt                        Medición de tiempos por paso
  Prefs.kt                            Preferencias locales
  Insets.kt                           Márgenes de barras del sistema
app/src/main/res/drawable/ic_*.xml    Iconos vectoriales de Lucide
app/src/main/res/layout/              Pantallas (XML + ViewBinding)
scripts/check-apk-permissions.sh      Comprueba permisos de red y firma del APK final
```

Dependencias: Kotlin, AppCompat, Material Components, Activity, CameraX (core, camera2, lifecycle, view). Sin librerías de red, sin Compose y sin analítica, para mantener el APK pequeño y ligero en teléfonos con 2 GB de RAM.

## Hoja de ruta

### Fase 2 — Procesado en Rust

- Módulo Rust compilado con `cargo-ndk` para `arm64-v8a` y `armeabi-v7a`, unido a Kotlin por JNI.
- Ráfaga de 3 a 6 fotos: alinear, promediar, balance de blancos, contraste local y nitidez suave.
- Procesado por bloques en segundo plano, dejando un núcleo libre para que la cámara nunca se congele.
- Si falta memoria: bajar ráfaga o resolución en lugar de cerrarse.
- Objetivo: menos de 4 segundos por foto de 12 MP, midiendo cada paso.
- Guardar original y mejorada, con comparación antes/después.

### Fase 3 — IA local

- Inferencia con LiteRT sobre una copia pequeña para aclarar fotos oscuras (Zero-DCE o una alternativa con licencia compatible con código abierto).
- Sin red: el modelo viaja dentro de la app.

## Licencia

[Apache License 2.0](LICENSE).

Los iconos vectoriales provienen de [Lucide](https://lucide.dev) y se usan bajo licencia ISC.
