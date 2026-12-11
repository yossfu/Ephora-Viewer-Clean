# EphoraSL 8.24

## 8.24 – Bloque 2: inventario real, outfits/ropa/HUDs y búsqueda de sitios

- `InventoryManager.kt` (nuevo): inventario REAL por capabilities (`FetchInventoryDescendents2` + `FetchLib2`, POST LLSD-XML, parse tolerante de `folders`/`items`); caché por carpeta, navegación multinivel, buscador local, `landmarks()` (AssetType 3, carpeta 3), `cofItems()` (COF 46), `outfitFolders()` (47/48), `noteWearablesUpdate()` (Low 382).
- `OutfitManager.kt` (nuevo): vestir/quitar wearables (`AgentIsNowWearing` Low 383 con tipos del 382 o heurística EN/ES 0..15), poner objetos/HUDs (`RezSingleAttachmentFromInv` Low 395, Pt 0), quitar (`DetachAttachmentIntoInv` Low 397), outfit completo (`RezMultiple` Low 396 firstDetachAll + wearables) + `bumpCofAndBake()` (re-lee COF, cap IncrementCOFVersion best-effort, `requestServerBake` force).
- Búsqueda: `MapNameRequest` en minúsculas + NUL; `DirPlacesQuery` Low 29 (Flags 0x04000001, Category -1, SimName "", Start 0) + `DirPlacesReply` Low 35 (ParcelID/Name/ForSale/Auction/Dwell) en la misma lista de Lugares; tocar un sitio -> `ParcelInfoRequest` Low 54 -> `ParcelInfoReply` Low 55 (GlobalX/Y/Z) -> teleport solo.
- `UdpCircuit`: builders nuevos + nombres 001D/0023/0036/0037/017F/018B/018C/018D. `AgentLoop`: emisores + `sniff()` 0023/0037 (0023/0037 fuera de RX-desconocidos) + guarda wearables del 017E. `LoginManager.Session`: `inventoryLibRoot`/`inventoryLibOwner`. `MainActivity`: `landmarksProvider = InventoryManager.cachedLandmarks()`.
- Paneles: `SearchPanel` combinado [Región]/[Sitio]; `InventoryPanel` navegador real (raíces, subir/atras, vestir/poner/teleport por ítem); `LandmarksPanel` autocarga + TP Low 65; `AvatarPanel` COF + Quitar; `OutfitsPanel` conjuntos + vestir completo.

## 8.23 – Bloque 1: mapa mundial, búsqueda de regiones y teletransporte

- `WorldMapManager.kt` (nuevo): tiles `map.secondlife.com/map-1-{gx}-{gy}-objects.jpg` (caché memoria centro+8 vecinas, `TileFrame` para `MapCanvas`); `searchRegion()` (MapNameRequest) + `parseMapBlockReply()`/`acceptMapBlockReply()` (Low 409) con `searchResults` + callback; `teleportToRegion()` (centro 128,128,25); gancho `landmarksProvider` (lo rellena el Bloque 2) + `teleportLandmark()`.
- `UdpCircuit`: builders `mapNameRequest()` (Low 408) y `teleportLandmark()` (Low 65) + nombres `MapNameRequest`/`MapBlockReply`/`TeleportLandmarkRequest`.
- `AgentLoop`: `sendMapNameRequest()`, `sendTeleportLandmark()`; `sniff()` parsea `MapBlockReply` (0xFFFF0199) a `WorldMapManager` (+ línea `MAP-REPLY`/`MAP-TX`/`TP-TX`); 0199 excluido de RX-desconocidos.
- `MapPanel` + `MapCanvas` + `panel_map.xml`: tap guarda punto y muestra "Teleportar aquí (X, Y)"; `MainActivity.tpHereDialog()` confirma y envía `sendTeleportHandle` con el handle actual; fondo de tiles + puntos coarse.
- `SearchPanel` + `panel_search.xml`: modo Lugares busca regiones, lista resultados (nombre + avatares), detalle + "Teleportar"; Personas/Grupos con estado honesto (llega después).
- `LandmarksPanel` + `panel_landmarks.xml`: lista `WorldMapManager.landmarks()` (vacía honesta hasta el Bloque 2) + "Teleportar a …" por landmark (Low 65).

## 8.22 – SLObjectInfo de Lumiya: attachmentID + bucle + buffers

- `PrimDecoder.attachmentIDFromState(state) = ((state and 0xF0) shr 4) or ((state and 0x0F) shl 4)` (regla exacta de `SLObjectInfo` de Lumiya): el campo `Prim` gana `attachmentId`; `isAttachment = (attachmentId != 0)` (el State crudo ya no decide). Toda búsqueda en `SlAttachmentPoints` usa `o.attachmentId`.
- Bucle de `SlWorldRenderer` restaurado (reglas `SLObjectInfo.updateWorldMatrix` + `DrawableAvatar`): attachment <=> `isAttachment` o ancestro avatar (`avatarAncestorOf()`: padre directo o raíz `tipo == 47`, máx 8 niveles); hijo del mundo sin padre se omite; hijo del mundo con padre usa `poseCached` (local rotado por el cuaternión del padre); el attachment nunca usa coords mundo: solo vía `drawRealAvatar` (rígido por `attachmentId`, rigged por `drawSkinnedMesh`). Avatares (`tipo == 47`) sin retorno temprano.
- `SKIN_PROGRAM_ENABLED = false` por ahora (solo vía rígida hasta validar los buffers directos).
- Punto 4 verificado: todo buffer que llega a `glBufferData`/`glVertexAttribPointer` es `allocateDirect` (`MeshAssets`, `PrimShapes`, `SlWorldRenderer`, `AvatarSkinWeights`, `MeshDiskCache`, `.llm` del avatar); además `vboFor`/`drawMesh`/`drawSkinnedMesh` rechazan cualquier buffer no directo (nunca SIGSEGV).

## 8.21 – attachment points Lumiya + pelvis sentada + buffers directos

- `SlAttachmentPoints.kt` (nuevo): tabla oficial de 55 `SLAttachmentPoint` de Lumiya (id, nombre, hueso, offset local `position`/`rotation`); `boneForPoint()` (hueso Lumiya si existe, si no `boneForAttachmentPoint()`), `isHUD()` (31..38 nunca se dibujan).
- `SlWorldRenderer.attachmentAnchor()`: hueso vía `boneForPoint()` + offset local del punto (`punto + punto⊗local`, `q = avatar⊗hueso⊗punto⊗local`).
- Attachments rígidos en su hueso exacto (Lumiya `DrawableAttachments`): malla con `hasSkin == false` y prims con forma se dibujan anclados al hueso con pose; HUDs y sin-pose se omiten (sin bola apilada).
- `drawRealAvatar()` + `resolveAttDress()`: `avatarPelvisHeight` (1.067f) solo se resta de pie (`parentId == 0L`); sentado (`parentId > 0L`) el origen es la sentada (Lumiya `DrawParts`: `pelvisToFoot = 0`), para que el avatar no se hunda.
- `MeshAssets.parseSkinInfo()`: mapa `joint_names` de attachment points a `mBone` (Lumiya `MeshData` + `pointsByName`): `Chest/Spine->mChest`, `Skull/Mouth/Chin/Ears/Nose->mHead`, `Eyeballs->mEye*`, `Pelvis/Stomach/Avatar Center->mPelvis`, `Pecs->mTorso`, `Neck->mNeck`, hombros/brazos/manos/caderas/piernas/pies a sus `m*`; si `boneIndex` da -1 se busca aquí antes de caer a pelvis.
- Punto 1 verificado: todos los `FloatBuffer`/`ShortBuffer` que llegan a `glBufferData`/`glVertexAttribPointer` (`MeshAssets`, `PrimShapes`, `SlWorldRenderer`, `AvatarSkinWeights`, `MeshDiskCache`) se crean con `ByteBuffer.allocateDirect(...).order(nativeOrder())` (nada de `wrap()`); `drawSkinnedMesh()` mantiene paleta ≤ 52 y la normal tras `if (skinNormalLoc >= 0)`.

## 8.20 – skinned estilo Lumiya (joint-vectors + bind-shape), sin mat4

- `AvatarSkinning.VERTEX_SKINNED`: `uniform vec4 uJointVectors[156]` (52 huesos × 3 `vec4`, filas 0-2 de cada matriz, como `fitsGL20() <= 52` y `MeshRiggingData.UpdateRiggedMatrices` de Lumiya) + `uniform mat4 uBindShapeMatrix`. El `mat4 uBones[56]` agotaba los uniforms de vértice en Adreno (228+ vec4) y su indexado dinámico provocaba el SIGSEGV; ahora son 164 vec4 con holgura.
- `AvatarAnimator.skinForPalette/skinForMesh`: empaquetan cada matriz 4x4 column-major a 12 floats `[m0,m4,m8,m12, m1,m5,m9,m13, m2,m6,m10,m14]`; los buffers reutilizados (`skinBufFor`/`skinMeshBufFor`) pasan a `paletteSize * 12`.
- `SlWorldRenderer.drawSkinnedMesh()`: valida `paletteSize <= 52` (si lo supera, omite el dibujo en GPU en vez de desbordar el uniform) y sube con `glUniform4fv(skinBonesLoc, nBones * 3, ...)` + `bind_shape_matrix` a `uBindShapeMatrix` (identidad para las mallas base `.llm`). `SKIN_PROGRAM_ENABLED = true` de nuevo: si el link falla, todo cae a vía rígida con la base siempre visible.
- `MeshAssets.Mesh.bindShape`: `bind_shape_matrix` del header skin por malla (null = identidad); ya NO se hornea en vértices/normales (hornearlo + pasarlo al shader lo aplicaría dos veces). `MeshDiskCache` pasa a formato `v7_` (guarda el bind por malla; purga las 8.02-8.19, que se re-descargan solas).

## 8.19 – skinned APAGADO + base siempre + joystick encima (3 arreglos urgentes del reporte 8.18)

- `SlWorldRenderer`: `SKIN_PROGRAM_ENABLED = false` (como la 8.14 estable): elimina de raíz el SIGSEGV nativo del driver Adreno en el shader skinned (`skinProgram` queda en 0 y el avatar usa la vía rígida en pose T).
- `drawRealAvatar()`: la base (`avatarUpper/Lower/Head`) se dibuja SIEMPRE (reporte 8.18: avatar invisible); ojos/pestañas intactos. El filtro `o.isAttachment == true` se mantiene mientras el skinned esté apagado (attachments omitidos, sin bola apilada).
- `MainActivity`: `JoystickView` (`joystickView`) y `actionButtons` (`ic_jump`/`ic_fly`) con `bringToFront()` sobre el `GLSurfaceView` al abrir el 3D (`chatBar`/`topBar` se re-suben para seguir arriba). Verificado el circuito: `onMove -> AgentLoop.setJoystick` -> tick 50 Hz (`lastMovementFlags`/`avatarYaw`) -> `AgentUpdate` UDP cada 100 ms de forma continua.

## 8.18 – clamp de huesos + attachments solo skinned + raw 24 MB

- `AvatarSkinning.VERTEX_SKINNED`: `i0/i1` con `clamp(...+0.5, 0.0, 55.0)` (un índice fuera de `[0,55]` era SIGSEGV en la Adreno al indexar `uBones[56]`). En `drawSkinnedMesh()`: se exigen `skinPos/uv/boneIdx/boneWgt/bonesLoc >= 0` y la normal es opcional (`useSkinNormal`; loc `-1` optimizada por el driver ya no entra a `glVertexAttribPointer`).
- Attachments, regla estricta anti-bola (reporte 8.17: `malla=[...:0,0,0]`, `beigeM` apilados): un attachment solo se dibuja con skinning real (padre avatar + alguna cara con `SkinnedBuffers` + `skinProgram != 0`); si no, se omite. Caras sin pesos omitidas, sin pose omitido, prims con forma omitidos y jamás cubo beige para attachments.
- `ImageAssets.maxRawBytes()`: tope duro de 24 MB en comprimidos (reporte 8.17: `rawMB=51.8`; holgura nativa para OpenJPEG/OpenGL).

Versión Android: 8.24 / versionCode 193.

## 8.17 – MAX_BONES 56 + escala 1 en rigged + base oculta con mesh + skinErr

- `AvatarSkinning`: `MAX_BONES = 56` y `uBones[56]` (56*4+4 = 228 vectores, dentro de los 256 de Adreno): con 32 las paletas de cuerpos/ropa mesh caían a vía rígida (pose T / `skinDraws=0`).
- `SlWorldRenderer.onSurfaceCreated()`: si `linkProgram(VERTEX_SKINNED)` lanza, el mensaje del driver se guarda en `skinInitErr` y sale en `GFX-DIAG` como `skinErr=` junto a `skinDraws` (diagnóstico instantáneo de si el GLES aceptó el shader).
- Rigged con padre avatar (`hasSkin`, cuerpo/cabeza/pelo/ropa): escala **siempre** `(1, 1, 1)` aunque el prim contenedor traiga `0.05` (vértices en metros reales; la escala 0.05 los aplastaba en una bolita). Cubre también la vía de cadena sin pose.
- Con cuerpo/cabeza mesh vestido y skinned, la base (`avatarUpper/Lower/Head`) ya no se dibuja encima (las prendas usan Alpha Masks; ojos/pestañas sí se dibujan). Se marca por agente durante el enq y se aplica desde el frame siguiente.
- `MeshAssets.parseWeights()`: verificado — pares `(joint, peso)` hasta 4 influencias, top-2 normalizadas a suma 1.0, terminador `0xFF` consumido también tras la 4ª (las dos variantes de exportador ya no desalinean vértices); `joint_names` por nombre contra `AvatarSkeleton` (mPelvis/mTorso/mChest/mNeck/mHead, collares, hombros, codos, muñecas, caderas, rodillas, tobillos + Bento mFace*/mHand*; desconocido → mPelvis).

Versión Android: 8.17 / versionCode 186.

## 8.16 – attachments a la base del cuerpo + baked del POST/EventQueue + skinDraws

- Attachments mesh con `hasSkin` e hijo de avatar (`14414826/14414828/14414829` del reporte 8.15): TODAS las caras usan exactamente la base del cuerpo (`parX, parY−1.067, parZ` + cuaternión/yaw del padre, escala 1); la cara con pesos sale por `drawSkinnedMesh` y la cara sin pesos sale rígida en la misma base (antes caía al hueso del `attachmentPoint` o a la cadena con rotación local y flotaba desfasada enfrente).
- `MeshAssets.unpackFace()`: `bind_shape_matrix` aplicada en marco SL (= convertida a Y-up, `R·B·v`) también a las normales (3x3 renormalizado; el sombreado no casaba). Disco `v6_` (las 8.02-8.15 se purgan y regeneran solas).
- Baked: la respuesta LLSD del POST a bake se extrae (`textures` → índice/UUID + `visual_params`) y se guarda con `AvatarAppearanceState.acceptBakedTextures()` (filtra vacíos/nulos/placeholders; toca singleton + `facesByAgent` propio); si trae baked, `BAKE-REQ` sale como `cof=X success=si baked=n`. Además `scanEventQueue()` rastrea `AgentSetAppearance`/`AvatarAppearance` en `EventQueueGet` en cada poll del `EQLoop`. El UDP `AvatarAppearance` (Low 158) sigue intacto como vía principal.
- Pose T: shader `VERTEX_SKINNED` verificado (`uBones[i0]*w.x + uBones[i1]*w.y`, índice dinámico en vértices válido en GLES 1.00) y `skinForPalette()`/`skinForMesh()` verificadas a marco del renderer (`toRendererSpace` Y-up); `GFX-DIAG` trae `skinDraws=N` (draws por `drawSkinnedMesh` en el frame; 0 con avatares en escena = nada llega al shader).

Versión Android: 8.16 / versionCode 185.

## 8.15 – animaciones en vivo + ropa/pelo mesh con skinning + bake al recibir COF

- Shader skinned ACTIVO (`SKIN_PROGRAM_ENABLED = true`): `drawSkinnedMesh()` con blindaje anti-crash 7.85 (valida `skin.indices/weights.capacity() >= vertexCount*2` antes de enlazar; apaga `posLoc/normalLoc/uvLoc` antes de cambiar a `skinProgram` y apaga los 5 atributos skinned al terminar + `invalidateDrawState()`; huesos acotados a `MAX_BONES`). El cuerpo ya se mueve y respira con `animPose`.
- Ropa/pelo mesh (`attachments` con `skin` en el header SLM): `MeshAssets` extrae `joint_names` → hueso del esqueleto, `inverse_bind_matrix` (corrige el bind del modelador) y `bind_shape_matrix`; `unpackFace()` lee `Weights` por cara (formato oficial `U8 joint + U16 influencia` terminado en `0xFF`, top-2 renormalizadas, paleta compacta de 32). En el renderer, cada cara se dibuja con `drawSkinnedMesh` en los pies del avatar; sin pesos/paleta excesiva/sin pose, anclaje rígido al hueso del `attachmentPoint` (`o.state` → `boneForAttachmentPoint`). Disco `v5_` (las 8.02-8.14 se purgan y regeneran solas).
- Rígidos (`hasSkin == false`, anillo/sombrero/bolso/prim): posición y rotación desde el hueso de su punto (`T(pelvis)*Qav*T(hueso+offset)*Q`) en vez de la cadena estática.
- Bake: al recibir appearance propia con `cofRx > 0` y baked faltantes + cap de bake, POST LLSD inmediato con `cof_version = cofRx` (throttle 30 s; el chequeo de 60 s sigue como respaldo). La llegada de appearance con ese COF ya no se confunde con "bake recibido" (la pre-bake trae `cofRx` sin baked: era el `cofPed=-1` con `cofRx=14`). Respaldo de cap `AppearanceService` si falta `UpdateAvatarAppearance`.

Versión Android: 8.15 / versionCode 184.

## 8.14 – cámara a la pelvis + subidas GL seguras + bake por wearables

- Cámara: el target usa la última pelvis conocida (`avRec`) caducada o no; `avFresh` ya no hunde el target al suelo cuando el avatar está quieto (>5 s sin ObjectUpdate propio).
- GL seguro: `textureFor` descarta el bitmap si se recicló antes de `texImage2D`; `vboFor` envuelve `glBufferData` en try/catch con chequeo de error GL (sin VBO, arrays del cliente). Los topes ya existían y se mantienen: 512 px por defecto (Media), 256 en vía de fondo, reduceLevel nativo, presupuesto de subidas por frame.
- Bake: handler nuevo `AgentWearablesUpdate` Low 382 (nadie lo procesaba): si es el propio, refresca el COF por inventario (throttle 60 s) y rearma el chequeo de 60 s. Además, si ni login ni inventario dan COF, se usa el de la última appearance recibida (caso 8.13: `cofRx=14` con `cofPed=-1` nunca pedía el bake). Sin esto no hay baked de ropa mesh antes del skinning.

Versión Android: 8.14 / versionCode 183.

## 8.13 – decode mesh como el oficial + terreno neutro + padres en publish

- `MeshAssets.unpackFace()`: YA NO multiplica por `NormalizedScale`. Verificado en el visor oficial (`indra/llmath/llvolume.cpp unpackVolumeFaces`: posiciones = dominio tal cual; `NormalizedScale` solo sube/baja tangentes y no toca el render; el tamaño final lo pone el Scale del prim). Multiplicarlo + el Scale en `drawMesh` contaba el tamaño dos veces: sofás gigantes. La conversión de ejes SL Z-up → OpenGL Y-up `(x,z,-y)` ya estaba bien y se mantiene. Disco `v4_` (las 8.02-8.12 se purgan y regeneran solas).
- `drawTerrain()`: capas sin textura GL enlazan una neutra 1x1 blanca (creada en `onSurfaceCreated`) en vez de `0`; ningún `sampler2D` queda a `0`. (Si queda tinte azulado, NO es el J2C nativo: ese escribe B,G,R,A = ARGB_8888 LE documentado y `texImage2D` lo valida.)
- `PrimDecoder.publish()`: tras el corte de presupuesto, se añaden los padres que falten hasta 3 niveles (copias): la pared cercana ya no pierde a su raíz lejana y `chainResolved()` no la oculta.

Versión Android: 8.13 / versionCode 182.

## 8.12 – nearM (top 5 cercanos) + auditoría de escala drawMesh

- `ADV-FRAME ... nearM=[id:parentId:distM:slX,slY,slZ:sx,sy,sz:meshId8:tex8]` (dentro de la línea existente): los 5 DrawItems más cercanos a la cámara ya dentro del frustum, excluyendo el avatar propio, con dedupe por prim. `enqueueItem` guarda `primId/parentId/meshId` en `DrawItem` y rastrea el top-5 en el hilo GL (frameLine se lee desde UI y no puede escanear la pasada).
- Auditoría `drawMesh` (requisito 2): verificado — UNA sola `Matrix.scaleM` por objeto (rígido línea 1526; skinned 1637; `drawMesh(item)` delega), `gl_Position=uMvp*...` único en el vertex shader, y `uObjectScale` solo se usa en el fragment para reconstruir UV de texgen (no toca posición). Sin doble escala: sin cambio de código.
- El sofá que llena la vista saldrá primero en `nearM` con su id, distancia real y escala: diagnóstico definitivo.

Versión Android: 8.12 / versionCode 181.

## 8.11 – PositionDomain en todos los formatos + diagnóstico f2825c51

- `numbers()` acepta `List` de `Number`, `FloatArray`, `DoubleArray` y `ByteArray` de floats LE; `domMinMax()` busca `Min`/`min` y `Max`/`max`. Si el dominio del sofá venía en otro formato o con minúsculas, ya no cae al fallback `[-0.5, 0.5]` que lo estiraba a 28 m.
- Diagnóstico en `MESH-ASSETS ... last=pd=min=... max=... keys=... pd=<tipo/valor crudo> skin=<bool>` solo para `f2825c51*`/`2f969c77*`: confirma al 100% qué trae ese mesh por dentro (sin línea nueva).

Versión Android: 8.11 / versionCode 180.

## 8.10 – sentados y attachments visibles (pose avatar + offset)

- Hijos de avatar (attachments: ropa/pelo/HUD, y avatares sentados) ya no se descartan: se dibujan con la pose resuelta `poseCached` (posición del avatar raíz + offset local rotado), como el visor oficial. Solo se omiten si el avatar no está en escena. El riggeado con `skin` sigue omitido hasta el pegado a huesos; los HUD con offset de pantalla caen fuera de la región y los filtra el skip 8.07.
- `drawRealAvatar` recibe la pose mundial del bucle (`x,y,z` + cuaternión + yaw) en vez de los campos crudos: el bot sentado en el asiento Animesh sale sobre el asiento, no en el origen. Sin padre no cambia nada (pose == rec).

Versión Android: 8.10 / versionCode 179.

## 8.09 – skin Animesh/Rigged + cadena de padres + disco v3

- `MeshAssets.Mesh` trae `hasSkin` (el header LLSD contiene `"skin"`): Animesh y Rigged Mesh tienen vértices en metros reales y la escala del prim es el bbox de animación, no el tamaño visual. Se serializa en `MeshDiskCache` (prefijo `v3_`: las mallas 8.02-8.08 se purgan y re-evalúan solas).
- `SlWorldRenderer`: malla con `hasSkin` en attachment o hijo de avatar (ropa/pelo riggeado) → `continue` (no se dibuja como estática sin huesos); Animesh del mundo (asiento con bot): cada eje de escala `> 3.0f` se sustituye por `1.0f` (el asiento 28.3x10.2x16.2 vuelve a tamaño real).
- Hijos con cadena de padres rota (abuelo ausente: `chainResolved` hasta 8 niveles) → `continue` antes de `x,y,z`/`enqueueItem` (pre-pase y enq, cuenta en `inv`): adiós a `malla=[...:0,0,-0]`.

Versión Android: 8.09 / versionCode 178.

## 8.08 – gigante fantasma + tex8 en bigM

- `enqueueItem()`: objeto no-avatar con `maxOf(sx,sy,sz) > 7.5f` cuya textura real aún no está en GPU (ni bitmap en CPU: descargando o 403) va a la pasada alfa con `tintA = 0.08f` en vez de salir como sólido blanco opaco. Rayos volumétricos, cúpulas de follaje y cajas de ambiente gigantes ya no encierran al jugador como bloques; al llegar la textura real se dibuja normal.
- `bigM` ahora `id:parentId:tipo:sx,sy,sz:alpha:meshId8:tex8` (tex = primera cara con UUID o tex base, vía `probeTex`): el reporte dice qué textura lleva cada gigante.

Versión Android: 8.08 / versionCode 177.

## 8.07 – high_lod primero + locales sin resolver fuera + pd del gigante

- `MeshAssets.fetchAndDecode()`: `lodNames` ahora `high_lod, medium_lod, low_lod, lowest_lod` (antes medium primero): los muebles con impostor/caja de colisión en `medium_lod` ya no salen deformados; la geometría real viene de `high_lod`.
- `MeshDiskCache` con prefijo `v2_` en disco: las mallas guardadas por la 8.02-8.06 (decodificadas desde `medium_lod`) se purgan una vez y se regeneran solas; el `mesh_cache` viejo de la 8.02 también se purga.
- `SlWorldRenderer` (pre-pase y bucle de enq): prim no-avatar con pose mundial fuera de la región (`slX/slY < 0.5 o > 255.5`, p. ej. hijas con locales sin resolver como `texM=[12423209:-1,-13,1]`) → `continue` (cuenta en `inv`): adiós a las piezas desubicadas en el borde `(0,0)`.
- `MeshAssets`: el `PositionDomain` (`Min`/`Max` como array LLSD de números, que `numbers()` ya acepta) del primer cara se guarda en `MESH-ASSETS ... last=ok:<id> ... pd=min=... max=...` cuando el id empieza por `f2825c51` o `2f969c77` (dentro de `last`, sin línea nueva).

Versión Android: 8.07 / versionCode 176.

## 8.06 – diagnóstico bigM + descarte de caras invisibles

- `ADV-FRAME` trae `bigM=[id:parentId:tipo:sx,sy,sz:alpha:meshId8]` con los 3 objetos dibujados dentro de 40 m con mayor volumen (`sx*sy*sz > 25`): dice qué prim es el gigante, su escala y si es caja transparente o mesh mal escalado.
- `enqueueItem()` descarta la cara (`return`) si `tintA <= 0.01` o la textura es `TEXTURE_TRANSPARENT` (`8dcd4a48-…`): detectores, sombras falsas y zonas de pose 100% invisibles ya no van a la pasada alfa.

Versión Android: 8.06 / versionCode 175.

## 8.05 – attachments por State + huérfanos en el origen fuera

- `PrimDecoder.Prim.isAttachment` nuevo: `true` si `State != 0` (attachmentPoint) en `ObjectUpdateCompressed`/`ObjectUpdate`, o si su `parentId` apunta a un avatar (`tipo == 47`). El `ParentID` del comprimido solo se aplica con flag `0x20` (antes un `0L` por defecto borraba el padre y dejaba al hijo huérfano en locales).
- El censo `attach` (`CENSO` y `ATTACH-ESTADO`) cuenta en vivo los objetos con `isAttachment == true`.
- `SlWorldRenderer`: `isAttachment == true` → `continue` (hasta el pegado a huesos); defensa extra: prim no-avatar con `parentId == 0` justo en `(0,0,0) ±0.5` → `continue`.

Versión Android: 8.05 / versionCode 174.

## 8.04 – hijos sin padre fuera + culling restaurado + enq medido por pasos

- Hijos/attachments desubicados en `(0,0,0)`: el hijo con `parentId > 0L` cuyo padre no está en `objMapReuse` se omite hasta que el padre esté presente (antes se dibujaba su pose local como global); el hijo directo de avatar (attachment/HUD) también se omite hasta el pegado a huesos. En `PrimDecoder.worldPosLocked`, cadena rota = null y `publish` los ordena al final para que no roben presupuesto.
- Culling: `GL_CULL_FACE` + `GL_BACK` reactivado antes de las pasadas opaca/alfa (las skyboxes/sim surrounds de una cara vistas por detrás parecían gigantes); terreno y agua lo desactivan en su propio dibujado.
- `enq=289 ms` con `enqD=0/0/0/0`: `updateVisibleMeshes` como máximo 1 vez/500 ms, y `enqD=m/s/e/a/map/vis/r` mide cada paso (mapa+pre-pase, visibles, resto del bucle).

Versión Android: 8.04 / versionCode 173.

## 8.03 – sin parpadeo al caminar + 4.º tramo del enq + meshes junto a texturas

- Suelo/objetos que desaparecían al caminar: plano cercano 0.25 → 0.10 m (la cámara pegada al terreno lo recortaba), `GL_CULL_FACE` desactivado antes del terreno y de la pasada opaca (caras con normales invertidas/pendiente se perdían según el ángulo), y margen +2.0 m en el culling por esfera (objetos grandes con origen descentrado se cortaban en bordes).
- Cuello del 4.º tramo de `enqD` (209 ms, = avatares): `poseOf()` recursivo ahora con caché por objeto (se re-resuelve solo si hijo o padre recibieron `ObjectUpdate`, vía `seen`); avatar propio a 30 Hz y lejanos (>12 m, antes >15 m) a 10 Hz con `FloatArray` de huesos reutilizado por (agente, malla) en vez de uno nuevo por frame; sub-desglose interno update/sample/skin (sin línea de reporte nueva).
- Mallas en disco en `cacheDir/meshes` junto al directorio activo de texturas (respaldo si la caché usa carpeta SAF; sin selector ni permisos extra), con migración silenciosa una vez desde el `mesh_cache` de la 8.02.

Versión Android: 8.03 / versionCode 172.

## 8.02 – caché de mallas en disco + RAM 512

- Nuevo `MeshDiskCache` (como `TexDiskCache` pero interno en `cacheDir/mesh_cache`): guarda cada `Mesh` desempaquetado en binario directo (nº caras + por cara vertexCount y bytes crudos), con LRU a 150 MB por `lastModified()`.
- `fetchAndDecode` consulta el disco antes de la red y reconstruye con `allocateDirect`; lo descargado por red se guarda en segundo plano. Segunda sesión sin re-descargar ni re-descomprimir mallas.
- `MAX_CACHE_ENTRIES` RAM 256 → 512: las cercanas sobreviven al girar la cámara.

Versión Android: 8.02 / versionCode 171.

## 8.01 – VBO 4096 + condena 403 rápida + LOD de avatares

- Sin thrashing de VBOs: `VBO_CACHE_MAX` 1024 → 4096 (el tope viejo recreaba ~20.380 VBOs/min con >1.000 sub-mallas).
- Cola HTTP destrabada: condena al primer 403 confirmado (tras 1 refresco de caps) en vez de 4 reintentos con backoff — los 8 workers quedan libres para las texturas con 200 OK. `MAX_QUEUE` 768 → 1536.
- LOD de avatares (enqD 137.6 ms con 15 avatares): animación a 30 Hz el propio y cercanos, 10 Hz los lejanos (>15 m) con `PoseResult` cacheado; ojos/pestañas solo a <=10 m (2 draws y 2 skinnings menos por avatar lejano).

Versión Android: 8.01 / versionCode 170.

## 8.00 – enq lock-free + VBO + caché por objeto

- Sin contención de locks en el enq: `ImageAssets.has()/alphaKind()` ahora leen un espejo `ConcurrentHashMap` (O(1), sin `@Synchronized`); antes competían con los hilos de descarga/decodificación >1.100 veces por frame.
- Caché de geometría por objeto: `MeshAssets.meshFast()` lock-free con generación (re-resuelve solo si la caché avanza), `PrimShapes.obtainIfCached()` sin build si el frame ya gastó >4 ms en formas, y UUIDs de caras normalizados una vez por cambio.
- VBOs reactivados (`VBO_ENABLED=true`, skinned sigue off): las mallas se suben una vez a VRAM; el desbindeo tras cada draw protege terreno y skinned. Si vuelve el crash nativo de la 7.85.1, este es el primer sospechoso.
- `FRAME-CPU` trae `enqD=m/s/e/a` (ms en malla, forma, encolado y avatar).
- Render-scale: ya existía desde 7.97 (`GfxSettings.renderScalePct` 70% + `setFixedSize`, en vivo, toques intactos); no se duplica.

Versión Android: 8.00 / versionCode 169.

## 7.99 – fix compilación + ViewerAsset solo + GL 640 + placeholder cercanía

- Compilación: `upgradeLowResAsync` nullable-safe (`e?.lowRes != true`) y `decodeBytes` con tipo explícito; adiós al `Unresolved reference` / llamada nullable en GitHub Actions.
- HTTP: si existe la cap `ViewerAsset` se usa SOLO ella (`GetTexture` solo como fallback si la región no la publica). Con `baseOk=VA:437/GT:0`, pedir ambas duplicaba los 403 y saturaba la cola.
- GPU/RAM: tope de texturas GL 256 → 640 y caché de bitmaps 384 → 640 (con ~247 texturas dibujadas a la vez el tope viejo expulsaba y recargaba sin parar).
- Mundo: los objetos sin malla/forma decodificada ya no quedan invisibles de cerca (<20 m): cubo con su escala y tinte como placeholder hasta que llega la geometría real; de lejos siguen sin dibujarse.

Versión Android: 7.99 / versionCode 168.

## 7.98 – pipeline de texturas (CPU/RAM/red/GPU)

- Decodificación progresiva nativa: `cp_reduce` en OpenJPEG (0=full, 1=mitad, 2=cuarto, 3=octavo) elegido por tope; sin bitmaps gigantes temporales.
- Sin bucles pixel a pixel en Kotlin: el nativo escribe B,G,R,A y `copyPixelsFromBuffer` vuelca directo; alfa medido sobre bytes.
- Fondo con `Range: bytes=0-32767` (32 KB): el parcial no va a disco ni se retiene; si no decodifica, la misma pasada reintenta completo; el 200 completo refina y persiste.
- Disco y refinamiento fuera del hilo de `AgentLoop` (pool de 2 en `Dispatchers.Default`, sin duplicados): el tick sigue procesando UDP.
- Subidas a GL con doble presupuesto por frame: conteo (6/4/2 por fps) + tiempo (2,5 ms); el resto espera al próximo frame.

Versión Android: 7.98 / versionCode 167.

## 7.97 – iconos exactos de la maqueta + resolución de render + agilidad estilo SL

- Iconos idénticos a la maqueta del generador: los 15 vectores reescritos desde los SVG (mismo viewport 64, mismo trazo claro `#F2F6FF`, mismo acento cian `#38E1FF`, mismos anchos; volar/saltar con su disco oscuro). Fondos y estilo también: barra degradada con borde cian y radio 12, botón › con fondo tenue, baldosas del desplegable Más con fondo y sus 4 iconos, botones circulares con radial, joystick con degradados.
- Resolución de render en % como el visor SL: 70% por defecto (la mitad de píxeles a sombrear, la UI sigue nítida), ajustable en Configuración (40–100%) y aplicada en vivo sin reiniciar.
- Carga del mundo más ágil, técnicas del visor SL/Firestorm adaptadas: refinamiento progresivo (lo lejano/fondo se ve primero en pequeño y se refina a completo sin re-descargar), kick de texturas que pide menos cuando el fps sufre, presupuesto de subidas a GL por frame (sin él, entrar a una región densa congelaba el frame), radio Far que sigue creciendo de cerca a lejos y caché de disco primero.
- Reporte: `upg=` en `TEX-PLAN`, `lowres=` en `TEX-ASSETS`, `up=` en `ADV-FRAME` y `render 70%` en el estado de Gráficos.

## 7.96 – menú fila de iconos (maqueta aprobada por el usuario)

- Barra superior como fila de iconos, sin nombre de región: chat (con badge), mapa, landmarks, avatar, vestuarios, buscar + flecha ›. En apaisado la fila trae los 12 iconos y la › solo abre tamaño de UI, Configuración y Salir. En vertical la › trae además Mundo 3D, Inventario, Objetos e Ir a casa.
- Drawer lateral eliminado (el DrawerLayout raíz se conserva para no tocar el cableado; sin vista de menú no abre). El botón ☰ del login se oculta.
- Cluster MOBA: SALTO abajo, VOLAR arriba-izquierda, correr mini. Zoom +/− fuera.
- Tamaño de UI Chica/Normal/Grande (×0.8/×1.0/×1.18) aplicado en caliente a barra, botones, palanca y chat; selector en Configuración y en el desplegable Más.
- Pestaña Local renombrada a Local · proximidad (el feed de proximidad ya vivía en la barra de chat translúcida). Icono de mundo nuevo (`ic_mundo`).

## 7.95 – bake pedido de verdad + fullscreen + anim tolerante + fps adaptativo

- Sin textura de avatar: el reporte 7.94 mostró `cofRx=14` con `cofPed=-1`: la appearance pre-bake llegaba con defectos y el chequeo la tomaba por bake hecho. Ahora `AvatarAppearanceState.needsBake` mira las cuatro caras baked (vacías, nulas, placeholders o iguales al defecto) y solo se salta la petición si las baked están; si no, `BAKE-FALTA-BAKED` + `BAKE-REQ`. Nueva línea `BAKE-CARAS` con `falta=si/no` siempre en el reporte.
- Fullscreen de juego: la barra de notificaciones ya no aparece (tema `windowFullscreen`, `applyFullscreen` al crear/volver/foco con modo inmersivo). Al pausar se suelta la palanca (evita avatar andando solo al volver).
- Animación: el `parse-fallo` ya trae motivo (`ANIM-FETCH parseFail=id8:motivo`) y la línea `ANIM-PARSEFAIL` con magia; el parser sujeta `ease` mayor que la duración en vez de rechazar y acepta `hand_pose` sin tope inventado.
- Rendimiento: con fps hundido (<10) tres segundos seguidos baja el radio visible (1.0 -> 0.65 -> 0.45) y lo sube con fps de sobra (>=25); línea `FPS-ADAPT` al cambiar. En regiones densas como MadPea es lo que devuelve el juego a fps jugables sin tocar ajustes.
- Movimiento: `POS-SIN-COARSE` deja marca cuando el coarse muere en marcha (antes la predicción parecía congelada sin explicación).

# EphoraSL 7.94

## 7.94 – caché de texturas en disco elegible + avatar/cámara/movimiento

- Carpeta elegible: Configuración trae tope de caché en disco (0/256/512/1024/2048 MB, 0 = off) y botón para elegir carpeta (selector del sistema, permiso persistente) o volver a la interna (`cacheDir/textures`). Los bytes J2C se guardan en cada descarga OK y se reinyectan antes del HTTP (máx 4 por tick): la segunda sesión ya no re-descarga. LRU por tamaño. Nueva línea `TEX-DISK` en el reporte.
- Ropa del avatar: el reporte 7.93 mostró baked reales pero `forb=60` con 403 en ambas caps — la condena era de por vida y las baked nunca volvían. Ahora caduca a los 15 min (reintento acotado solo si sigue necesitándose) + nueva línea `TEX-FORB8` con la muestra de condenadas para cazarlo.
- Cámara a los pies: la z predicha se congelaba caminando y el objetivo quedaba bajo la pelvis; ahora easing lento hacia el coarse con puerta anti-basura (|ez| <= 12 m, el coarse a veces trae z = 0).
- Movimiento torpe: `MeshAssets` por lotes (regex compilado una vez, un solo kick por cambio de conjunto, reintento cada 5 s) para bajar el `enq` de `FRAME-CPU`.
- Animaciones: `ANIM-PARSEFAIL` con content-type, longitud y magia cuando un `.anim` no parsea (18 fallos ciegos en la 7.93).

Versión Android: 7.94 / versionCode 163.

# EphoraSL 7.92

## 7.92 – caras de toro/tubo/esfera + bakes del avatar + texturas ágiles

- Texturas enormes en algunos prims: la pared exterior de toros/tubos/esferas salía con la cara 1 (valor inicial del Soup) en vez de la oficial (wiki Face: outside=0 sin corte; 0=cut-end, 1=outside, 2=cut-begin con corte). Donde la cara 0 lleva repetición y la 1 no, la textura salía enorme. Las cajas ya estaban bien (verificado cara por cara contra la wiki) y el repeat del terreno (16 m) coincide con el visor (`DETAIL_SCALE = 1/16`).
- Avatar: las baked reales llegan en la TE del propio rec del avatar (caras 8-11), pero el dibujado solo miraba la appearance (vacía: `tex=0 rx=-`) → avatar blanco. Ahora usa primero sus baked y luego la appearance. Los placeholders azules `IMG_USE_BAKED_*` ya no se piden ni se dibujan en ningún camino (malla, forma, avatar, prefetch): adiós al "dice bake upper/lower". La ropa de sistema es parte del baked (llega con el bake del servidor, que ya se pide solo); la ropa de malla ya se dibujaba y ahora con texturas reales.
- Pose T: el pipeline de animación está completo y verificado (parser contra 3 fuentes, 7 anims descargadas, poses muestreadas). Para cazar por qué se ve en T, el reporte ahora dice `avatar=visible-skin|sin-uuid|sin-pose` (¿llega la pose a los huesos o el avatar va rígido y por qué?).
- Agilidad móvil: calidad por defecto Media (512 px, configurable en panel Config: Baja 256 / Media 512 / Alta 1024). Prioridad a lo cercano ya existía y se verificó: publish, lista de texturas y peticiones van ordenados por distancia.
- Costuras (empalmes): pesos y matrices verificados contra el visor; el `clamped` del reporte es inofensivo (vértices de influencia única en el último joint). Si el diagnóstico nuevo apunta a `skin`, se sigue con los pivotes del esqueleto.

Version Android: 7.92 / versionCode 161.

# EphoraSL 7.91

## 7.91 – textura rotada como el visor + diagnostico de palanca

- Algunas texturas no encajaban: el shader aplicaba escala y rotacion permutados y el giro en sentido contrario al visor oficial (`llface.cpp xform`: centrar, ROTAR, escalar, descentrar+offset; `s=x*c+y*s, t=-x*s+y*c`). Con textura por defecto (rot 0, rep 1) ambas formulas coinciden — por eso las paredes se veian bien y fallaban "algunos otros prims" (los que traen rotacion/repeticion).
- Palanca: auditado el camino completo (JoystickView -> setJoystick -> AgentUpdate 10 Hz + prediccion). Las versiones 7.88-7.90 no lo tocaron y la sesion 7.89 demuestra que funciona (linea MOV con desplazamiento del servidor). La sesion 7.90 no trae ninguna entrada de palanca (servidor estatico, sin AU-ENVIA/MOV). Para probarlo, `AU-ENVIA` ahora trae `joy=x,y` con la posicion de la palanca en cada arranque de movimiento.
- Comentario RGBA corregido (el blanco opaco en cable es 00,00,00,00, no FF en alfa).

Version Android: 7.91 / versionCode 160.

# EphoraSL 7.90

## 7.90 – orden ConstructionData comprimido (las paredes eran cilindros)

- Causa de "paredes que salen como circulos huecos con su textura": `parseShape23` leia el orden del mensaje full (PathCurve+ProfileCurve juntos) tambien en `ObjectUpdateCompressed`, donde el orden real es otro (LM-ObjectManager.cs:2581-2604: PathCurve solo al inicio, profileCurve tras PathSkew; 23 B igual, con lo que el offset de textura seguia cuadrando y las texturas si llegaban). Todo quedaba desplazado: `pe=0.488` era PathScaleX=100 colado en PathEnd, y el perfil leia PathBegin (=0, circulo) en vez de Square (=1): cada caja salia como medio cilindro hueco.
- Nuevo `parseShape23Comp` con el orden comprimido; el full sigue con `parseShape23`. Sin cambios de offsets: la textura sigue leyendose en el mismo sitio.
- Como comprobarlo: en el reporte `SHAPE-MUESTRA` los prims por defecto deben dar `pb=0 pe=1 qb=0 qe=1 prof=1` (antes `pe=0.488 prof=0`).

Version Android: 7.90 / versionCode 159.

# EphoraSL 7.89

## 7.89 – agua real del sim + pose profunda + SHAPE-HISTO

- Agua real: `TerrainComposition` lee la altura del agua del `RegionHandshake` (antes se saltaba y el plano quedaba fijo en 20 m, lo que podia tapar suelo seco o dejar seco el fondo marino). El reporte muestra `agua=<m>` en `TERRAIN-TEX`. `drawWater` usa esa altura con fallback 20.
- Pose profunda: `poseOf` resuelve hasta 8 niveles de linkset (antes 2); las hijas profundas ya no caen a posicion local cruda.
- Diagnostico `SHAPE-HISTO` en el reporte: top 6 de formas `path/prof/hole=pedidas/ok/fallo`. Dice si el fallo es parseo (pedidas sin ok) o render (ok sin verse). No cambia geometria: el parse y el generador ya se verificaron byte a byte contra libopenmetaverse/visor oficial.
- El comentario de `waterHeight` quedo bajo el bloque 7.84; no se toca por la regla de una sentencia por linea (solo se agrego el campo y su reset).

Version Android: 7.89 / versionCode 158.

# EphoraSL 7.88

## 7.88 – login negro formal + recordar usuario

- Diseno login en negro formal: fondo negro, tarjeta de vidrio negro con borde luz, campos oscuros, botones cristal (degradado blanco translucido, texto negro). Solo toca el login: drawables nuevos (`btn_crystal`, `login_card_bg`, `login_field_bg`) para no alterar el resto de la app.
- Recordar usuario: al pulsar ENTRAR se guarda usuario/apellido-opcional/inicio en `SharedPreferences` (`ephora_login`) y se restauran al abrir la app, tras cerrar sesion o cerrar la app. Checkbox "Recordar usuario" (activado por defecto); si se desactiva, se borra lo guardado. La password jamas se guarda.

Version Android: 7.88 / versionCode 157.

# EphoraSL 7.71

This build corrects the Second Life world-object pipeline at the wire-format boundary. The critical ConstructionData block is 23 bytes (not 31); both ObjectUpdate and ObjectUpdateCompressed now advance over the exact protocol layout before reading TextureEntry and ExtraParams.

It also fixes renderer coordinate basis for generated prim geometry, increases world/mesh/texture budgets, and avoids evicting active terrain textures.

The goal is a recognizable Second Life scene: actual prim topology (boxes, cylinders, tubes, spheres, cut/hollow/taper/twist forms), mesh objects, and then their textures, rather than proxy boxes.


## 7.72 – World loader / terrain / texture upload

Cambios principales:
- El `ObjectUpdate` completo usa el bloque de construcción correcto de 23 bytes antes de `TextureEntry`.
- `ObjectUpdateCompressed` conserva el orden oficial de campos opcionales y decodifica `ExtraParams`/mesh.
- Los objetos listos (forma o mesh) tienen prioridad sobre registros que todavía no tienen geometría.
- La escena no inventa cubos para objetos sin geometría válida.
- Las texturas reensambladas no se consideran listas hasta que OpenJPEG produce un `Bitmap` utilizable.
- La caché de bitmaps se limpia al iniciar una nueva sesión/región.
- Las texturas GLES limpian errores GL antiguos antes del upload y manejan NPOT con `CLAMP_TO_EDGE` sin mipmap.
- El terreno expone en diagnóstico sus cuatro UUID y cuántas texturas tienen `Bitmap` disponible.
- Presupuesto procedural aumentado para permitir más prims cercanos en la escena.

Versión Android: 7.72 / versionCode 140.


## 7.93 – Avatar lógico: appearance, animación local y diagnóstico de fps

Cambios principales:
- `AvatarAppearance` es Low 158 (verificado en `message_template.msg` v2.0 del visor oficial): en el cable llega como `FF FF 00 9E` (mid `0xFFFF009E`); el handler esperaba `158` y nunca disparaba, así que no llegaban baked, shape ni `VisualParams` de nadie. Ahora sí.
- El avatar propio se anima en local como el visor oficial (STAND/WALK/SIT de `llanimationstates.cpp`) cuando el sim no manda su `AvatarAnimation`; con datos frescos del sim no se toca nada.
- `ACK-RAW` se muestrea 1/100 (era ~80% del tráfico de log); el procesado de acks y reintentos no cambia.
- Nuevas líneas de diagnóstico (formatos existentes intactos): `FRAME-CPU` (desglose cam/terr/enq/pass + máximo), `BAKE-ESTADO`, `SELF-ANIM`.
- Modo ahorro: con fps < 15 la vía de fondo de texturas pide 12 en vez de 48 (lo visible no se recorta).

Versión Android: 7.93 / versionCode 162.
