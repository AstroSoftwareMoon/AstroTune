package com.opentune.data.lyrics

/**
 * The words songs in Spanish and English use most, without accents: enough to
 * tell the words of a run-together line apart when no other source has the song.
 */
internal object LyricsWords {
    val spanish: Set<String> by lazy {
        val words = read(SPANISH)
        // "Tirado" is sung, and written, "tirao".
        words + words.filter { it.length > 4 && it.endsWith("ado") }.map { it.dropLast(3) + "ao" }
    }

    val english: Set<String> by lazy { read(ENGLISH) }

    private fun read(list: String): Set<String> = list.split(Regex("\\s+")).filterTo(HashSet()) { it.isNotEmpty() }

    private const val SPANISH = """
        a abrazar abrazarte abrazo abrazos abril abrir adios agosto al algo alguien algun alguna algunas algunos alla alli alma amar amarte amiga amigo amigos
        amor amores andar ando angel angeles ansias antes aqui arena asi atras aun aunque ayer azul baby baila bailando bailar baile baja bajando bajar bajo
        barrio bebido bebiendo bendito besar besarte beso besos bien blanco boca bonita bonito borracho brazos buena bueno busca buscando buscar buscarte cada
        cadera caderas caer caliente calla callado calle calles calma calor cama cambiar camino cancion cansado cantando cantar cara casa casi cayendo cayo
        celos cerca cerrar cerveza cicatriz cielo cintura ciudad claro cobarde coche comido comigo como completo con conmigo conocer conocerte conoci
        conociste contar contigo contra copa copas corazon coro correr corriendo cosa cosas creer creo cual cualquier cualquiera cuando cuanto cuarto cuenta
        cuento cuerpo culpa curar curarme dame dar darte de decir decirte deja dejame dejar dejaron dejaste dejo del dentro desde despacio despertar despierta
        despierto despues dia diablo dias dice dicen dices dicho diciembre diciendo dije dijiste dijo dijeron dime dinero dios diras dire distancia doler dolor domingo
        donde dormida dormido dormir dos duele dura durmiendo duro e el ella ellas ellos empezar en enamorada enamorado enamorar enamorarme encima encontrar
        encontrarte encontre enero entender entiendo entonces entre entro era eran eras eres es esa esas escucha escuchando escuchar ese eso esos espera
        esperando esperar esta estaba estaban estabas estamos estan estar estaras estare estas este esto estos estoy estrellas estuve eterna eterno falta
        febrero feliz fiesta fin flor flores forma foto fotos frio fue fuego fuera fueras fueron fuerte fui fuiste gana ganas gente golpe golpes gracias
        grande guapa guerra guitarra gusta gustas ha haber habia habla hablando hablar hace hacer hacerme hacerte haces hacia haciendo hago han haras hare
        haria harias has hasta hay haya he hecho hemos herida heridas hice historia hizo hola hombre hora horas hoy hubiera igual infierno infinito intento
        invierno ir irme jamas juego jueves jugar julio junio juntos la labios lado lagrimas largo las le lejos lentito lento les libre llama llamame llamar
        llamarte llamaste llega llegar llegaste llego llegue lleva llevame llevar llevarte llevo llora llorando llorar lloro lluvia lo loca loco locura
        loquito los luces luego lugar luna lunes luz madre madrugada mal mala maldita maldito malo mama manana manera mano manos mar martes marzo mas mayo me
        medio mejor memoria menos mensaje mensajes mente mentira mentiras mi mia miedo mientras miercoles mil mio mira mirada mirame mirando mirar mirarme
        mirarte mire mis misma mismo mitad momento morena morir muchas mucho muero muerte mueve muevete mujer mundo musica muy na nada nadie necesito negro
        nena ni nina ninguna ninguno nino no noche noches nombre nos nosotros noviembre nuestra nuestro nueva nuevo nunca o octubre ojos ola olas olvidar
        olvidarte olvide olvido otono otra otras otro otros oye pa palabra palabras papa para parece parte partido pasa pasado pasando pasar paso paz pecado
        pedir pegadito pegate pelo pena pensando pensar pensarte pense pequena pequeno perder perdi perdido perdon perdona pero perro piel piensa piensas
        pienso pierde pies piso playa plaza poco poder podido podria podrias pongo por porque prefiero pregunta primavera primera primero prometo pronto pude
        pueblo puede pueden puedes puedo puerta pues puesto punto que queda quedar quedarme quede quedo querer quererme quererte queria querias querido
        querria querrias quien quiera quieras quiere quieren quieres quierete quiero quisiera quizas rapido rato razon recordando recordar recordarte recuerdo
        recuerdos regresa reia reina reir reloj riendo risa rojo rompe romper rompio rompiste ropa rosa rosas rota roto rumba sabado sabe saber sabes sabia
        sabor sal sale salgo salido saliendo salimos salio salir sanar santo se sea seas seguir segundo senti sentido sentimos sentir septiembre ser sera
        seras sere si sido siempre siendo siente sientes siento siga sigo sigue siguiente silencio sin sino sitio sobre sol sola solo solos somos son sonando
        sonar sonrie sonriendo sonrisa soy su suave sube subido subir suelo suelta suena suenan sueno suenos suerte supiera supieran supieras supimos supiste
        supo sus tal tambien tan tanta tantas tanto tarde te telefono tendras tendre tenemos tener tenerte tengo tenia tenido ti tiempo tiene tienen tienes
        tierra tirado tirar toca tocar tocarme tocarte toda todas todavia todo todos tomar tonto tormenta tranquila tras tres triste tu tus tuve tuya tuyo
        ultima ultimo un una unas uno unos va vale valiente vamonos vamos van vas vaya ve veces vela ven venga venir veo ver vera verano veras verdad vere
        verme verte ves vestido vez vi viaje vida viendo viene vienes viento viernes vino vio visto viva vivi vivido vivimos vivir vivo volar volvemos volver
        volveras volveria volvi volvio volviste voy voz vuela vuelta vuelve vuelvo y ya yo zapatos
    """

    private const val ENGLISH = """
        an and are arms around as at away baby back be been believe better black blue boy break bring but by call came can cause change close cold come could
        crazy cry dance dark day days deep did do does done door down dream dreams each eyes face fall far feel feeling fight find fire first fly for forever
        from get girl give go goes going gone good got had hand hands has have he head hear heart her here high him his hold home how i if in is it its just
        keep kiss knew know last late leave left let life light lights like little live long look lose lost love made make man many me mind mine more morning
        move my need never new night no not nothing now of off oh on one only open or other our out over own people place play please rain ready real really
        right run said same save say see set she should show side sky sleep slow so some somebody something soul stand stars start stay still stop sun sure
        sweet take talk tell than that the their them then there these they thing things think this thought through time to together told tonight too touch
        true try turn under until up us wait walk wanna want was watch way we well went were what when where which while who why will wish with without wonder
        world would wrong yeah you young your
    """
}
