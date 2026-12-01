// Quest Play – antes de conectar: comprobar si la PlayStation está encendida, en reposo o apagada,
// y despertarla si está en reposo (paquete WAKEUP de Remote Play, el mismo que usa la app oficial).
package com.metallic.chiaki.session

import android.util.Log
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.DiscoveryService
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

object ConsoleWaker
{
	private const val TAG = "ConsoleWaker"

	enum class State { READY, STANDBY, NO_RESPONSE }

	/** Pregunta directamente a la consola por su estado (protocolo de descubrimiento de Remote Play). */
	fun probe(host: String, ps5: Boolean, timeoutMs: Int = 1200): State
	{
		return try
		{
			DatagramSocket().use { s ->
				s.soTimeout = timeoutMs
				val version = if(ps5) "00030010" else "00020020"
				val msg = "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:$version\n".toByteArray()
				s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(host), if(ps5) 9302 else 987))
				val buf = ByteArray(2048)
				val p = DatagramPacket(buf, buf.size)
				s.receive(p)
				val text = String(buf, 0, p.length, StandardCharsets.UTF_8)
				when
				{
					text.startsWith("HTTP/1.1 200") -> State.READY
					text.startsWith("HTTP/1.1 620") -> State.STANDBY
					else -> State.NO_RESPONSE
				}
			}
		}
		catch(e: SocketTimeoutException) { State.NO_RESPONSE }
		catch(e: Exception) { Log.w(TAG, "probe", e); State.NO_RESPONSE }
	}

	private fun credential(registKey: ByteArray): Long?
	{
		val end = registKey.indexOfFirst { it == 0.toByte() }
		val text = registKey.copyOfRange(0, if(end >= 0) end else registKey.size).toString(StandardCharsets.UTF_8)
		return try { text.toULong(16).toLong() } catch(e: NumberFormatException) { null }
	}

	sealed class Result
	{
		object Ready : Result()
		data class Unreachable(val message: String) : Result()
	}

	/**
	 * Deja la consola lista para conectar. Llama a [onStatus] con el progreso. Bloquea (usar en otro hilo).
	 * [cancelled] permite abandonar la espera si el usuario sale.
	 */
	fun ensureAwake(info: ConnectInfo, onStatus: (String) -> Unit, cancelled: () -> Boolean): Result
	{
		val name = if(info.ps5) "PS5" else "PS4"
		repeat(2) { if(probe(info.host, info.ps5) == State.READY) return Result.Ready }

		val cred = credential(info.registKey)
		var seenStandby = probe(info.host, info.ps5) == State.STANDBY
		if(cred != null)
		{
			onStatus("Despertando la $name…")
			try { DiscoveryService.wakeup(null, info.host, cred.toULong(), info.ps5) } catch(e: Throwable) { Log.w(TAG, "wakeup", e) }
		}
		val start = System.currentTimeMillis()
		var lastWake = start
		while(!cancelled())
		{
			val elapsed = (System.currentTimeMillis() - start) / 1000
			when(probe(info.host, info.ps5, 1500))
			{
				State.READY ->
				{
					onStatus("$name lista, conectando…")
					Thread.sleep(2500)   // dejar que arranque el servicio de Uso a distancia
					return Result.Ready
				}
				State.STANDBY ->
				{
					seenStandby = true
					onStatus("Despertando la $name… ${elapsed}s")
					// repetir el aviso de vez en cuando por si se perdió el paquete
					if(cred != null && System.currentTimeMillis() - lastWake > 8000)
					{
						lastWake = System.currentTimeMillis()
						try { DiscoveryService.wakeup(null, info.host, cred.toULong(), info.ps5) } catch(_: Throwable) { }
					}
				}
				State.NO_RESPONSE ->
				{
					onStatus(if(seenStandby) "Despertando la $name… ${elapsed}s" else "Buscando la $name… ${elapsed}s")
					if(!seenStandby && elapsed >= 15)
						return Result.Unreachable(
							"La $name no responde en la red (${info.host}). Enciéndela con el botón PS, o en la consola activa " +
								"Ajustes → Sistema → Ahorro de energía → Funciones en reposo → «Permanecer conectado a Internet» " +
								"y «Habilitar el encendido desde la red».")
				}
			}
			if(elapsed >= 45)
				return Result.Unreachable("La $name no terminó de despertar. Prueba a encenderla con el botón PS.")
		}
		return Result.Unreachable("Cancelado")
	}
}
