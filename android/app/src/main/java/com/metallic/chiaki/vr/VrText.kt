// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import java.util.Locale

/**
 * Texts shown inside the headset. Kept in code instead of resources so the language
 * can be switched in the VR menu, independent of the language of the headset.
 */
class VrText private constructor(val portuguese: Boolean)
{
	companion object
	{
		fun of(language: VrLanguage): VrText = when(language)
		{
			VrLanguage.PORTUGUESE -> VrText(true)
			VrLanguage.ENGLISH -> VrText(false)
			VrLanguage.AUTO -> VrText(Locale.getDefault().language == "pt")
		}
	}

	private fun t(pt: String, en: String) = if(portuguese) pt else en

	// Help panel
	val helpTitle get() = t("Segure o botão de menu esquerdo e aperte", "Hold the left menu button, then press")
	val helpEntries get() = listOf(
		"A" to t("Primeira pessoa", "First person"),
		"B" to t("Botão PS", "PS button"),
		"Y" to t("Ajustes de VR", "VR settings"),
		t("Clique do analógico dir.", "Right stick click") to "Touchpad",
		t("Analógico dir. ↑ / ↓", "Right stick up / down") to t("Tamanho da tela", "Screen size"),
		t("Gatilho direito", "Right trigger") to t("Centralizar tela", "Recenter screen"),
		t("Grip direito", "Right grip") to t("Modo da câmera", "Head camera mode"),
		t("Analógico esquerdo", "Left stick") to "D-pad",
		t("Grip esquerdo", "Left grip") to "Create",
		t("Gatilho esquerdo", "Left trigger") to t("Sair do stream", "Leave the stream")
	)

	val helpGamepad get() = t("DualSense, segure Create: + △ ajustes · + ✕ 1ª pessoa · + ○ centralizar · + □ câmera · + Options touchpad",
		"DualSense, hold Create: + △ settings · + ✕ first person · + ○ recenter · + □ head camera · + Options touchpad")

	// Menu
	val menuTitle get() = t("Ajustes de VR", "VR settings")
	val menuHint get() = t("Analógico: escolher e mudar   ·   A: confirmar   ·   B: voltar ao jogo",
		"Stick: choose and change   ·   A: confirm   ·   B: back to the game")
	val style get() = t("Estilo", "Style")
	val styleChoose get() = t("escolher ▸", "choose ▸")
	fun preset(p: VrPreset) = when(p)
	{
		VrPreset.IMMERSIVE -> t("Imersão total", "Full immersion")
		VrPreset.FULL -> t("Tela cheia", "Fill the view")
		VrPreset.CINEMA -> t("Cinema", "Cinema")
		VrPreset.DRIVING -> t("Dirigir", "Driving")
		VrPreset.ROOM -> t("No seu quarto", "In your room")
	}
	val screenSize get() = t("Tamanho da tela", "Screen size")
	val screenDistance get() = t("Distância da tela", "Screen distance")
	val screenCurve get() = t("Curvatura da tela", "Screen curve")
	fun curve(percent: Int) = when
	{
		percent <= 4 -> t("Plana", "Flat")
		percent <= 35 -> t("Suave ($percent%)", "Gentle ($percent%)")
		percent <= 70 -> t("Média ($percent%)", "Medium ($percent%)")
		else -> t("Forte ($percent%)", "Strong ($percent%)")
	}
	val screenHeight get() = t("Altura da tela", "Screen height")
	val headCamera get() = t("Câmera da cabeça", "Head camera")
	fun headMode(m: HeadMode) = when(m)
	{
		HeadMode.FOLLOW -> t("Seguir a cabeça", "Follow")
		HeadMode.PEEK -> t("Espiar (dirigir)", "Peek (driving)")
		HeadMode.OFF -> t("Desligada", "Off")
	}
	val headSensitivity get() = t("Sensibilidade da cabeça", "Head sensitivity")
	val screenSmoothness get() = t("Suavidade da tela", "Screen smoothness")
	val handAim get() = t("Mirar com a mão", "Aim with your hand")
	val environment get() = t("Ambiente", "Surroundings")
	fun environment(e: VrEnvironment) = when(e)
	{
		VrEnvironment.DARK -> t("Escuro", "Dark")
		VrEnvironment.IMMERSIVE -> t("Imersão total", "Full immersion")
		VrEnvironment.GLOW -> t("Reflexo do jogo", "Game glow")
		VrEnvironment.SKYLINE -> t("Pôr do sol", "Sunset")
		VrEnvironment.ROOM -> t("Seu quarto", "Your room")
	}
	val environmentBrightness get() = t("Brilho do ambiente", "Surroundings brightness")
	val rumble get() = t("Vibração", "Rumble")
	val quality get() = t("Qualidade da imagem", "Picture quality")
	fun quality(q: VrQuality) = when(q)
	{
		VrQuality.AUTO -> t("Do app", "From the app")
		VrQuality.Q720 -> "720p"
		VrQuality.Q1080 -> "1080p"
		VrQuality.Q1440 -> t("1440p (PS5, mais nítida)", "1440p (PS5, sharper)")
	}
	val language get() = t("Idioma", "Language")
	fun language(l: VrLanguage) = when(l)
	{
		VrLanguage.AUTO -> t("Do headset", "From the headset")
		VrLanguage.PORTUGUESE -> "Português"
		VrLanguage.ENGLISH -> "English"
	}
	val recenter get() = t("Centralizar a tela agora", "Recenter the screen now")
	val back get() = t("Voltar ao jogo", "Back to the game")
	val leave get() = t("Sair do stream", "Leave the stream")
	val yes get() = t("Sim", "Yes")
	val no get() = t("Não", "No")
	val off get() = t("Desligada", "Off")

	// Messages
	val connecting get() = t("Conectando ao PS5…", "Connecting to the PS5…")
	val connectionLost get() = t("A conexão caiu", "The connection dropped")
	fun reconnecting(attempt: Int, max: Int) = t("Reconectando… (tentativa $attempt de $max)", "Reconnecting… (attempt $attempt of $max)")
	val reconnectHint get() = t("Deixe o PS5 ligado e perto do roteador.   B: voltar à lista", "Keep the PS5 on and close to the router.   B: back to the list")
	val streamEnded get() = t("O stream terminou", "The stream ended")
	val consoleOff get() = t("O PS5 foi desligado ou entrou em repouso.", "The PS5 was turned off or went to rest mode.")
	val retryOrLeave get() = t("A: tentar de novo   ·   B: voltar à lista", "A: try again   ·   B: back to the list")
	val couldNotStart get() = t("Não foi possível iniciar o stream", "Could not start the stream")
	fun reason(text: String) = t("Motivo: $text", "Reason: $text")
	val qualityFallback get() = t("1440p não funcionou neste console. Voltando para 1080p…", "1440p did not work with this console. Going back to 1080p…")
	val qualityChanging get() = t("Mudando a qualidade da imagem…", "Changing the picture quality…")

	// Login PIN
	val pinTitle get() = t("PIN de login do PS5", "PS5 login PIN")
	val pinWrong get() = t("PIN incorreto. Tente de novo.", "Wrong PIN. Please try again.")
	val pinHint get() = t("↑ ↓: número   ·   ← →: posição   ·   A: confirmar   ·   B: sair",
		"Up / down: digit   ·   left / right: position   ·   A: confirm   ·   B: leave")
}
