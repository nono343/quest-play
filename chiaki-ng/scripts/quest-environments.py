#!/usr/bin/env python3
# Quest Play – convierte los entornos de un archivo .obb (motor Xenko 3.2) en paquetes .qpenv
# para el modo cine (cpp/cinema-scene.c). Las texturas se quedan en ASTC 4x4, tal cual las lee la GPU de las Quest.
#
#   pip install lz4
#   python quest-environments.py enviroments.obb salida/
#   adb push salida/. /sdcard/Android/data/app.questplay/files/environments/
#
# Los paquetes NO van dentro de la APK: son del usuario (~1 GB) y cada uno los genera desde su propio .obb.
#
# Espacio de la sala: metros, como el espacio LOCAL de OpenXR: el espectador en el origen, a la altura de los ojos
# (es el asiento que eligió el autor del entorno), mirando hacia -Z.
#
# Formato .qpenv (little endian):
#   "QPE1", u32 versión (1), u32 tipo (0 = sala con malla, 1 = cielo cubemap),
#   u32 pantalla: 0 = la sala no tiene (la del juego, como esté en Ajustes); 1 = pantalla de cine: la del juego
#       va encima, con su tamaño; 2 = monitor o tele: la del juego va en su sitio pero con el tamaño de Ajustes,
#   f32 pantalla de la sala (ya delante del espectador): ancho, alto, altura del centro, distancia al centro,
#       radio de la curva (0 = plana),
#   u32 nº de texturas, u32 nº de mallas
#   mallas:   i32 textura base, i32 textura de luz de pantalla (-1 = ninguna), u32 modo (0 opaco, 1 recorte por alfa,
#             2 mezcla alfa, 3 aditivo, 4 pantalla del entorno: brilla con el color del juego),
#             u32 nº de vértices, u32 nº de índices, f32 [x y z u v] * vértices, u32 índices
#   texturas: u32 ancho, alto, caras (1 o 6), niveles, sRGB (0/1); u64 bytes; bloques ASTC 4x4 (cara a cara, cada una
#             con todos sus niveles, del mayor al menor)

import math
import os
import struct
import sys
import zipfile

import lz4.block

SCENES = {   # nombre del paquete: modelo del entorno
	'Auditorium': 'Environments/Auditorium/Auditorium',
	'ComputerRoom': 'Environments/ComputerRoom/ComputerRoom',
	'DarkCinema': 'Environments/DarkCinema/DarkCinema',
	'FirstClass': 'Environments/FirstClass/FirstClass',
	'GamingRoom': 'Environments/GamingRoom/GamingRoom',
	'HomeCinema': 'Environments/HomeCinema/HomeCinema',
	'HomeTheater': 'Environments/HomeTheater/HomeTheater',
	'ModernApartmentDay': 'Environments/ModernApartment/ModernApartmentDay',
	'ModernApartmentEvening': 'Environments/ModernApartment/ModernApartmentEvening',
	'ModernApartmentNight': 'Environments/ModernApartment/ModernApartmentNight',
	'PersonalTheater': 'Environments/PersonalTheater/PersonalTheater',
	'Riverbed': 'Environments/Riverbed/Riverbed',
	'Terrace': 'Environments/Terrace/Terrace',
}
SKIES = {'SpaceSky': 'Environments/SpaceSky', 'PurpleNebula': 'Environments/PurpleNebula'}

ASTC_4x4 = {1130: 0, 1131: 1}   # PixelFormat de las texturas del .obb → sRGB
CINEMA_SCREEN_MIN_W = 2.0        # una pantalla del entorno más ancha que esto es «de cine»
FORMAT_SIZE = {2: 16, 6: 12, 16: 8, 28: 4, 10: 8, 34: 4, 87: 4, 11: 8, 13: 8, 24: 4}


def mode_for(texture_url):
	n = texture_url.lower()
	if 'plants' in n: return 1
	if 'rainbow' in n or 'projector_light' in n: return 3
	if 'glass' in n or 'transparent' in n: return 2
	return 0


# ------------------------------------------------------------------ bundle Xenko (XKB1)
class Bundle:
	def __init__(self, obb):
		self.zip = zipfile.ZipFile(obb)
		names = self.zip.namelist()
		index = next(n for n in names if n.endswith('/default.bundle'))
		data = next(n for n in names if n.endswith('.bundle') and n != index)
		self.objs, self.assets = self._index(self.zip.read(index))
		self.data = self.zip.open(data)

	@staticmethod
	def _index(d):
		p = 16
		def i32():
			nonlocal p; v = struct.unpack_from('<i', d, p)[0]; p += 4; return v
		def oid():
			nonlocal p; h = d[p + 1:p + 17].hex(); p += 17; return h
		for _ in range(i32()): oid()          # dependencias
		for _ in range(i32()): oid()          # bundles incrementales
		objs = {}
		for _ in range(i32()):
			h = oid()
			start, end, size = struct.unpack_from('<qqq', d, p); comp = d[p + 24]; p += 29
			objs[h] = (start, end, comp)
		assets = {}
		for _ in range(i32()):
			p += 1
			n, p = vint(d, p)
			name = d[p:p + n].decode('utf8'); p += n
			assets[name] = oid()
		return objs, assets

	def get(self, url):
		start, end, comp = self.objs[self.assets[url]]
		self.data.seek(start)
		d = self.data.read(end - start)
		if not comp: return d
		out = bytearray(); p = 0
		while p < len(d):
			flags, p = vint(d, p); size, p = vint(d, p)
			if flags & 1:
				csize, p = vint(d, p)
				out += lz4.block.decompress(d[p:p + csize], uncompressed_size=size); p += csize
			else:
				out += d[p:p + size]; p += size
		return bytes(out)


def vint(d, p):
	r = s = 0
	while True:
		b = d[p]; p += 1; r |= (b & 0x7f) << s; s += 7
		if b < 128: return r, p


def rstr(d, p):
	n, p = vint(d, p)
	return d[p:p + n].decode('utf8', 'replace'), p + n


def chunk(d):
	"""Cabecera «KNHC» de Xenko: (inicio del objeto, referencias [(tipo, url)])."""
	assert d[:4] == b'KNHC'
	_, p = rstr(d, 8)
	obj, refs_at = struct.unpack_from('<ii', d, p)
	n = struct.unpack_from('<i', d, refs_at)[0]; q = refs_at + 4; refs = []
	for _ in range(n):
		t, q = rstr(d, q); u, q = rstr(d, q)
		refs.append((t.split(',')[0], u))
	return obj, refs


def texture(b, url):
	"""(ancho, alto, caras, niveles, sRGB, bloques ASTC)"""
	d = b.get(url)
	i = d.find(b'TKTX', 0, 400)
	dim, w, h, depth, faces, levels, fmt, size = struct.unpack_from('<8I', d, i + 4)
	if fmt not in ASTC_4x4: raise ValueError(f'{url}: formato {fmt} no admitido')
	return w, h, faces, levels, ASTC_4x4[fmt], d[i + 36:i + 36 + size]


def buffer(b, url):
	d = b.get(url)
	i = d.find(b'=null') + 5
	size = struct.unpack_from('<I', d, i + 14)[0]
	return d[i + 18:i + 18 + size]


def material_textures(b, url):
	try: return [u for t, u in chunk(b.get(url))[1] if t.endswith('Texture')]
	except Exception: return []


# ------------------------------------------------------------------ modelo
def meshes(b, url):
	"""Lista de (nombre, material, posiciones, uvs, índices) de un Xenko.Rendering.Model."""
	d = b.get(url)
	obj, refs = chunk(d)
	q = obj + 3
	count = struct.unpack_from('<i', d, q)[0]; q += 5
	slots = []
	for _ in range(count):
		if d[q] == 1: slots.append(None); q += 3
		else: slots.append(refs[struct.unpack_from('<i', d, q + 1)[0]][1]); q += 7
	bufs = {}
	out = []
	p = d.find(b'\x08POSITION', obj)
	while p >= 0:
		elements = struct.unpack_from('<i', d, p - 4)[0]
		vref = struct.unpack_from('<i', d, p - 8)[0]
		end = p - 67; name = ''
		for L in range(1, 80):
			if d[end - L - 1] == L: name = d[end - L:end].decode('utf8', 'replace'); break
		q = p; layout = {}; off = 0
		for _ in range(elements):
			s, q = rstr(d, q)
			idx, fmt, o = struct.unpack_from('<iii', d, q); q += 12
			if o == -1: o = off
			layout[s + str(idx)] = o; off = o + FORMAT_SIZE.get(fmt, 0)
		_, _, vcount, stride, voff = struct.unpack_from('<iiiii', d, q); q += 21
		iref = struct.unpack_from('<i', d, q)[0]; q += 4
		is32 = d[q]; q += 1
		icount, ioff, mat = struct.unpack_from('<iii', d, q)
		for r in (vref, iref):
			if refs[r][1] not in bufs: bufs[refs[r][1]] = buffer(b, refs[r][1])
		vb, ib = bufs[refs[vref][1]], bufs[refs[iref][1]]
		pos = [struct.unpack_from('<3f', vb, voff + k * stride + layout['POSITION0']) for k in range(vcount)]
		uv = [struct.unpack_from('<2f', vb, voff + k * stride + layout['TEXCOORD0']) for k in range(vcount)] \
			if 'TEXCOORD0' in layout else [(0.0, 0.0)] * vcount
		nrm = [struct.unpack_from('<3f', vb, voff + k * stride + layout['NORMAL0']) for k in range(vcount)] \
			if 'NORMAL0' in layout else [(0.0, 0.0, 1.0)] * vcount
		ind = list(struct.unpack_from(('<%dI' if is32 else '<%dH') % icount, ib, ioff))
		material = slots[mat] if 0 <= mat < len(slots) else None
		out.append((name, material, pos, uv, nrm, ind))
		p = d.find(b'\x08POSITION', p + 1)
	return out


def room_screen(ms):
	"""La pantalla de la sala que el espectador tiene delante (o la más grande si ninguna lo está):
	(tipo, giro, desplazamiento x, ancho, alto, altura, distancia, radio) o None."""
	found = []
	for name, _, pos, _, nrm, _ in ms:
		if not name.lower().startswith('screen'): continue
		yaw = math.atan2(sum(n[0] for n in nrm), sum(n[2] for n in nrm))
		c, s = math.cos(-yaw), math.sin(-yaw)
		rot = [(x * c + z * s, y, -x * s + z * c) for x, y, z in pos]
		xs = [v[0] for v in rot]; ys = [v[1] for v in rot]
		w, h = max(xs) - min(xs), max(ys) - min(ys)
		cx = (max(xs) + min(xs)) / 2
		mid = [v[2] for v in rot if abs(v[0] - cx) < 0.15 * w]
		edge = [v[2] for v in rot if abs(v[0] - cx) > 0.4 * w]
		zc = sum(mid) / len(mid) if mid else sum(v[2] for v in rot) / len(rot)
		ze = sum(edge) / len(edge) if edge else zc
		sag = ze - zc
		radius = (w * w / 4 + sag * sag) / (2 * sag) if sag > 0.01 * w else 0.0
		off = abs(math.atan2(cx, -zc))   # cuánto hay que girar la cabeza para verla
		found.append((off, w * h, (yaw, cx, w, h, (max(ys) + min(ys)) / 2, -zc, radius)))
	if not found: return None
	ahead = [f for f in found if f[0] < math.radians(30)]
	best = min(ahead, key=lambda f: f[0]) if ahead else max(found, key=lambda f: f[1])
	yaw, cx, w, h, cy, dist, radius = best[2]
	return (1 if w >= CINEMA_SCREEN_MIN_W else 2), yaw, cx, w, h, cy, dist, radius


def pack_scene(b, url, out):
	ms = meshes(b, url)
	screen = room_screen(ms)
	if screen:   # girar la sala para que su pantalla quede justo delante
		kind, yaw, cx, sw, sh, sy, sdist, sradius = screen
	else:
		kind = 0; yaw = cx = sw = sh = sy = sdist = sradius = 0.0
	c, s = math.cos(-yaw), math.sin(-yaw)
	textures = []; tex_index = {}
	def tex(u):
		if u not in tex_index: tex_index[u] = len(textures); textures.append(u)
		return tex_index[u]
	draws = []
	for name, material, pos, uv, _, ind in ms:
		is_screen = name.lower().startswith('screen')
		tx = material_textures(b, material) if material and not is_screen else []
		if not tx and not is_screen: continue
		pts = [(x * c + z * s - cx, y, -x * s + z * c) for x, y, z in pos]
		verts = bytearray()
		for (x, y, z), (u, v) in zip(pts, uv):
			verts += struct.pack('<5f', x, y, z, u, v)
		if is_screen:
			draws.append((-1, -1, 4, len(pos), verts, ind, name))
			continue
		t0 = tex(tx[0]); t1 = tex(tx[1]) if len(tx) > 1 else -1
		mode = mode_for(tx[0])
		draws.append((t0, t1, mode, len(pos), verts, ind, name))
	# opacos primero, luego recortes, transparentes, aditivos y las pantallas del entorno
	draws.sort(key=lambda d: d[2])
	with open(out, 'wb') as f:
		f.write(b'QPE1' + struct.pack('<III5fII', 1, 0, kind, sw, sh, sy, sdist, sradius, len(textures), len(draws)))
		for t0, t1, mode, nv, verts, ind, _ in draws:
			f.write(struct.pack('<iiIII', t0, t1, mode, nv, len(ind)))
			f.write(verts); f.write(struct.pack('<%dI' % len(ind), *ind))
		for u in textures: write_texture(f, texture(b, u))
	if screen:
		print(f'  {"pantalla de cine" if kind == 1 else "monitor o tele"} de {sw:.2f} x {sh:.2f} m a {sdist:.2f} m '
			f'({math.degrees(2 * math.atan(sw / 2 / sdist)):.0f}°), centro a {sy:+.2f} m, '
			f'{"plana" if not sradius else f"radio {sradius:.1f} m"}, giro {math.degrees(yaw):.0f}°')
	print(f'  {len(draws)} mallas, {len(textures)} texturas')
	for t0, t1, mode, nv, _, ind, name in draws:
		print(f'    {name}: {nv} vértices, {len(ind) // 3} triángulos, textura {t0}{f" + luz {t1}" if t1 >= 0 else ""}, modo {mode}')


def write_texture(f, t):
	w, h, faces, levels, srgb, data = t
	f.write(struct.pack('<IIIIIQ', w, h, faces, levels, srgb, len(data)))
	f.write(data)


def pack_sky(b, url, out):
	t = texture(b, url)
	with open(out, 'wb') as f:
		f.write(b'QPE1' + struct.pack('<III5fII', 1, 1, 0, 0, 0, 0, 0, 0, 1, 0))
		write_texture(f, t)
	print(f'  cubemap {t[0]}x{t[1]}, {t[2]} caras, sRGB {t[4]}')


def main():
	if len(sys.argv) != 3:
		print(__doc__ or 'uso: quest-environments.py <archivo.obb> <carpeta de salida>'); sys.exit(1)
	b = Bundle(sys.argv[1])
	os.makedirs(sys.argv[2], exist_ok=True)
	for name, url in SCENES.items():
		if url not in b.assets: print(f'{name}: no está en el .obb'); continue
		print(name); pack_scene(b, url, os.path.join(sys.argv[2], name + '.qpenv'))
	for name, url in SKIES.items():
		if url not in b.assets: print(f'{name}: no está en el .obb'); continue
		print(name); pack_sky(b, url, os.path.join(sys.argv[2], name + '.qpenv'))


if __name__ == '__main__':
	main()
