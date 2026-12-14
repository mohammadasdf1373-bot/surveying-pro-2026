package com.surveyingpro

import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.geom.GeometryCollection
import org.locationtech.jts.geom.Polygon
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Parcel splitting driven by the complete user-drawn baseline polyline.
 * The baseline is transformed into a local orthogonal frame; source CAD
 * entities are never changed. Each cut partitions the remaining JTS geometry,
 * so accepted pieces and the final remainder share exact cut boundaries.
 */
internal object PolylineParcelLayoutGeometry {
    private val factory = GeometryFactory()
    private const val EPS = 1e-8

    private data class Frame(
        val source: List<Vertex>,
        val polygon: Polygon,
        val ux: Double,
        val uy: Double,
        val nx: Double,
        val ny: Double,
        val minX: Double,
        val minY: Double,
        val maxX: Double,
        val maxY: Double,
        val template: Vertex
    )
    private data class P(val x: Double, val y: Double)
    private data class Cut(val point: P, val tangent: P)

    private fun clean(vertices: List<Vertex>): List<Vertex> {
        val out = ArrayList<Vertex>()
        vertices.forEach { p ->
            if (!p.e.isFinite() || !p.n.isFinite()) return emptyList()
            if (out.isEmpty() || hypot(p.e-out.last().e, p.n-out.last().n) > EPS) out.add(p)
        }
        if (out.size > 1 && hypot(out.first().e-out.last().e, out.first().n-out.last().n) <= EPS) out.removeAt(out.lastIndex)
        return out
    }

    private fun frame(polygon: List<Vertex>, baseline: List<Vertex>): Pair<Frame, List<P>>? {
        val source = clean(polygon)
        val path = clean(baseline)
        if (source.size < 3 || path.size < 2) return null
        val firstDx = path[1].e-path[0].e
        val firstDy = path[1].n-path[0].n
        val length = hypot(firstDx, firstDy)
        if (length <= EPS) return null
        val ux = firstDx/length
        val uy = firstDy/length
        val nx = -uy
        val ny = ux
        fun local(v: Vertex) = P(v.e*ux+v.n*uy, v.e*nx+v.n*ny)
        val sourceLocal = source.map(::local)
        val coords = (sourceLocal.map { Coordinate(it.x,it.y) } + Coordinate(sourceLocal.first().x,sourceLocal.first().y)).toTypedArray()
        val poly = try { factory.createPolygon(factory.createLinearRing(coords)) } catch (_: Exception) { return null }
        if (!poly.isValid || poly.area <= EPS) return null
        val env = poly.envelopeInternal
        val f = Frame(source,poly,ux,uy,nx,ny,env.minX,env.minY,env.maxX,env.maxY,source.first())
        return f to path.map(::local)
    }

    private fun world(f: Frame, p: Coordinate): Vertex =
        Vertex(p.x*f.ux+p.y*f.nx, p.x*f.uy+p.y*f.ny, f.template.h, f.template.color, f.template.layer)

    private fun polygonComponentCount(geometry: Geometry): Int {
        return when (geometry) {
            is Polygon -> 1
            is GeometryCollection -> (0 until geometry.numGeometries).sumOf { polygonComponentCount(geometry.getGeometryN(it)) }
            else -> 0
        }
    }

    private fun makePiece(f: Frame, geometry: Geometry, remainder: Boolean = false): SplitGeometry.Piece? {
        // A parcel must be one connected polygon. Do not silently package two
        // disconnected islands into one "parcel" just because their areas add up.
        // JTS may return MultiPolygon after clipping a concave boundary; that is
        // a topology change which needs a different cut, not a drawable bridge.
        if (geometry.isEmpty || geometry.area <= EPS || !geometry.isValid) return null
        if (polygonComponentCount(geometry) != 1) return null
        val rings = ArrayList<List<Vertex>>()
        fun collect(g: Geometry) {
            if (g is Polygon) {
                // Keep the exterior and every interior boundary ring. Dropping
                // interior rings preserves the numeric area but changes the
                // actual parcel boundary shown/exported to CAD.
                val exterior = g.exteriorRing.coordinates.dropLast(1).map { world(f,it) }
                if (exterior.size >= 3 && SplitGeometry.area(exterior) > EPS) rings.add(exterior)
                for (i in 0 until g.numInteriorRing) {
                    val hole = g.getInteriorRingN(i).coordinates.dropLast(1).map { world(f,it) }
                    if (hole.size >= 3 && SplitGeometry.area(hole) > EPS) rings.add(hole)
                }
            } else {
                for (i in 0 until g.numGeometries) {
                    val child = g.getGeometryN(i)
                    if (child !== g) collect(child)
                }
            }
        }
        collect(geometry)
        if (rings.isEmpty()) return null
        return SplitGeometry.Piece(rings.first(),geometry.area,geometry.length,remainder,rings)
    }

    private fun pathLength(path: List<P>): Double =
        path.zipWithNext().sumOf { (a,b) -> hypot(b.x-a.x,b.y-a.y) }

    private fun station(path: List<P>, distance: Double): Cut? {
        var remaining = distance
        for (i in 0 until path.lastIndex) {
            val a=path[i]; val b=path[i+1]
            val dx=b.x-a.x; val dy=b.y-a.y
            val len=hypot(dx,dy)
            if (len <= EPS) continue
            if (remaining <= len || i == path.lastIndex-1) {
                val t=(remaining/len).coerceIn(0.0,1.0)
                return Cut(P(a.x+dx*t,a.y+dy*t),P(dx/len,dy/len))
            }
            remaining -= len
        }
        return null
    }

    private fun halfPlane(f: Frame, cut: Cut, before: Boolean): Geometry? {
        val span=max(max(f.maxX-f.minX,f.maxY-f.minY),1.0)
        val m=span*8.0+100.0
        val tx=cut.tangent.x; val ty=cut.tangent.y
        val nx=-ty; val ny=tx
        val c=cut.point
        val coords = if (before) arrayOf(
            Coordinate(c.x-tx*m-nx*m,c.y-ty*m-ny*m),
            Coordinate(c.x-tx*m+nx*m,c.y-ty*m+ny*m),
            Coordinate(c.x+nx*m,c.y+ny*m),
            Coordinate(c.x-nx*m,c.y-ny*m),
            Coordinate(c.x-tx*m-nx*m,c.y-ty*m-ny*m)
        ) else arrayOf(
            Coordinate(c.x+nx*m,c.y+ny*m),
            Coordinate(c.x-nx*m,c.y-ny*m),
            Coordinate(c.x+tx*m-nx*m,c.y+ty*m-ny*m),
            Coordinate(c.x+tx*m+nx*m,c.y+ty*m+ny*m),
            Coordinate(c.x+nx*m,c.y+ny*m)
        )
        return try { factory.createPolygon(coords) } catch (_: Exception) { null }
    }

    private fun splitAt(f: Frame, remaining: Geometry, cut: Cut): Pair<Geometry,Geometry>? {
        val before=halfPlane(f,cut,true) ?: return null
        val after=halfPlane(f,cut,false) ?: return null
        return try {
            val a=remaining.intersection(before)
            val b=remaining.intersection(after)
            if (a.isEmpty || b.isEmpty || a.area <= EPS || b.area <= EPS) null else Pair(a,b)
        } catch (_: Exception) { null }
    }

    private fun frontageFixed(f: Frame, path: List<P>, width: Double): List<SplitGeometry.Piece>? {
        val total=pathLength(path)
        if (total <= width+EPS) return null
        var remaining: Geometry=f.polygon
        val result=ArrayList<SplitGeometry.Piece>()
        var d=width
        var guard=0
        while (d < total-EPS && guard++ < 500) {
            val cut=station(path,d) ?: return null
            val split=splitAt(f,remaining,cut) ?: return null
            result.add(makePiece(f,split.first) ?: return null)
            remaining=split.second
            d+=width
        }
        makePiece(f,remaining,true)?.let { result.add(it) }
        return if (result.size>=2 && abs(result.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) result else null
    }

    private fun inwardSign(f: Frame, path: List<P>): Double {
        val a=path.first(); val b=path[1]
        val tx=b.x-a.x; val ty=b.y-a.y
        val cx=f.polygon.interiorPoint.x; val cy=f.polygon.interiorPoint.y
        return if (tx*(cy-a.y)-ty*(cx-a.x) >= 0.0) 1.0 else -1.0
    }

    private fun offsetPath(path: List<P>, distance: Double, sign: Double): List<P> {
        if (distance <= EPS) return path
        return path.indices.map { i ->
            val prev=path[max(0,i-1)]
            val next=path[min(path.lastIndex,i+1)]
            val l1=hypot(path[i].x-prev.x,path[i].y-prev.y).coerceAtLeast(EPS)
            val l2=hypot(next.x-path[i].x,next.y-path[i].y).coerceAtLeast(EPS)
            val n1=P(-(path[i].y-prev.y)/l1*sign,(path[i].x-prev.x)/l1*sign)
            val n2=P(-(next.y-path[i].y)/l2*sign,(next.x-path[i].x)/l2*sign)
            var mx=n1.x+n2.x; var my=n1.y+n2.y
            val ml=hypot(mx,my)
            if (ml<=EPS) { mx=n1.x; my=n1.y } else { mx/=ml; my/=ml }
            val denom=abs(mx*n2.x+my*n2.y).coerceAtLeast(0.25)
            val scale=min(distance/denom,distance*4.0)
            P(path[i].x+mx*scale,path[i].y+my*scale)
        }
    }

    private fun depthBand(f: Frame, path: List<P>, from: Double, to: Double, sign: Double): Geometry? {
        val a=offsetPath(path,from,sign)
        val b=offsetPath(path,to,sign)
        val ring=a.map { Coordinate(it.x,it.y) } + b.asReversed().map { Coordinate(it.x,it.y) }
        if (ring.size<4) return null
        val closed=ring+ring.first()
        return try {
            val strip=factory.createPolygon(factory.createLinearRing(closed.toTypedArray()))
            f.polygon.intersection(strip)
        } catch (_: Exception) { null }
    }

    // Offset only the current frontage interval. Its two ends use the
    // interval's own segment normals; interior bends use a bounded miter join.
    private fun offsetInterval(points: List<P>, distance: Double, sign: Double): List<P> {
        if (points.size < 2 || distance <= EPS) return points
        fun normal(a:P,b:P):P {
            val len=hypot(b.x-a.x,b.y-a.y).coerceAtLeast(EPS)
            return P(-(b.y-a.y)/len*sign,(b.x-a.x)/len*sign)
        }
        return points.indices.map { i ->
            val n = when(i) {
                0 -> normal(points[0],points[1])
                points.lastIndex -> normal(points[i-1],points[i])
                else -> {
                    val n1=normal(points[i-1],points[i])
                    val n2=normal(points[i],points[i+1])
                    var x=n1.x+n2.x; var y=n1.y+n2.y
                    val len=hypot(x,y)
                    if(len<=EPS) n1 else {
                        x/=len; y/=len
                        val denom=abs(x*n2.x+y*n2.y).coerceAtLeast(0.25)
                        val scale=min(distance/denom,distance*4.0)
                        return@map P(points[i].x+x*scale,points[i].y+y*scale)
                    }
                }
            }
            P(points[i].x+n.x*distance,points[i].y+n.y*distance)
        }
    }

    private fun pathPosition(path: List<P>, distance: Double): Pair<Int,Double>? {
        var remaining = distance.coerceAtLeast(0.0)
        for (i in 0 until path.lastIndex) {
            val a=path[i]; val b=path[i+1]
            val length=hypot(b.x-a.x,b.y-a.y)
            if (length<=EPS) continue
            if (remaining<=length || i==path.lastIndex-1) {
                return i to (remaining/length).coerceIn(0.0,1.0)
            }
            remaining-=length
        }
        return null
    }

    /** Slice two corresponding paths using the same source-segment parameters. */
    private fun correspondingSlice(source: List<P>, shifted: List<P>, from: Double, to: Double): Pair<List<P>,List<P>>? {
        val a=pathPosition(source,from) ?: return null
        val b=pathPosition(source,to) ?: return null
        fun interpolate(path: List<P>, index: Int, t: Double): P {
            val p=path[index]; val q=path[index+1]
            return P(p.x+(q.x-p.x)*t,p.y+(q.y-p.y)*t)
        }
        val base=ArrayList<P>()
        val offset=ArrayList<P>()
        base.add(interpolate(source,a.first,a.second))
        offset.add(interpolate(shifted,a.first,a.second))
        for (i in a.first+1..b.first) {
            if (i<source.size && i<=b.first) {
                base.add(source[i])
                offset.add(shifted[i])
            }
        }
        base.add(interpolate(source,b.first,b.second))
        offset.add(interpolate(shifted,b.first,b.second))
        return base to offset
    }

    /**
     * Fixed frontage width with target area per parcel. Each parcel is bounded
     * by the exact traced baseline interval and a solved inward offset curve;
     * bent baseline vertices are preserved and the unallocated tail remains one
     * geometry remainder. Source CAD entities are never edited.
     */
    fun fixedFrontageTargetArea(
        polygon: List<Vertex>,
        frontage: Double,
        targetArea: Double,
        baseline: List<Vertex>
    ): List<SplitGeometry.Piece>? {
        if (!frontage.isFinite() || frontage<=EPS || !targetArea.isFinite() || targetArea<=EPS) return null
        val (f,path)=frame(polygon,baseline) ?: return null
        val total=pathLength(path)
        if (total<=frontage+EPS) return null

        // Straight frontage mode: keep each interval on the selected baseline fixed,
        // but solve the opposite endpoint along the far parcel boundary from target area.
        // This creates trapezoidal parcels (not constant-width offset strips).
        if (path.size == 2) {
            val sign = inwardSign(f, path)
            val ring = f.polygon.exteriorRing.coordinates.dropLast(1)
            val minFarX = ring.minOf { it.x }
            val maxFarX = ring.maxOf { it.x }
            // Sample the far-side envelope from every real exterior edge. The
            // candidate parcel is still intersected with the complete source
            // polygon, so concavities and notches remain clipped to true geometry.
            fun farAt(x: Double): P? {
                if (x < minFarX-EPS || x > maxFarX+EPS) return null
                val candidates = ArrayList<P>()
                for (i in ring.indices) {
                    val a = P(ring[i].x, ring[i].y)
                    val b = P(ring[(i + 1) % ring.size].x, ring[(i + 1) % ring.size].y)
                    val dx = b.x-a.x
                    if (abs(dx) <= EPS) {
                        if (abs(x-a.x) <= EPS) {
                            candidates.add(a)
                            candidates.add(b)
                        }
                    } else if (x >= min(a.x,b.x)-EPS && x <= max(a.x,b.x)+EPS) {
                        val t = ((x-a.x)/dx).coerceIn(0.0,1.0)
                        candidates.add(P(x,a.y+(b.y-a.y)*t))
                    }
                }
                return candidates.maxByOrNull { it.y*sign }
            }
            if (ring.size >= 3) {
                val startX = path.first().x
                val endX = path.last().x
                val startFar = farAt(startX)
                if (startFar != null && endX > startX+EPS && maxFarX > startFar.x+EPS) {
                    var remaining: Geometry = f.polygon
                    val result = ArrayList<SplitGeometry.Piece>()
                    var from = 0.0
                    var farFrom = startFar.x
                    var guard = 0
                    val tolerance = max(1e-5, targetArea*1e-6)

                    fun trapezoid(start: Double, end: Double): Geometry? {
                        val p0 = station(path, from)?.point ?: return null
                        val p1 = station(path, from+frontage)?.point ?: return null
                        val q0 = farAt(start) ?: return null
                        val q1 = farAt(end) ?: return null
                        val coords = arrayOf(
                            Coordinate(p0.x,p0.y), Coordinate(p1.x,p1.y),
                            Coordinate(q1.x,q1.y), Coordinate(q0.x,q0.y),
                            Coordinate(p0.x,p0.y)
                        )
                        return try {
                            val candidate = factory.createPolygon(coords)
                            if (!candidate.isValid || candidate.area <= EPS) null else remaining.intersection(candidate)
                        } catch (_: Exception) { null }
                    }

                    while (from+frontage <= total+EPS && farFrom < maxFarX-EPS && guard++ < 499) {
                        val maximum = trapezoid(farFrom,maxFarX) ?: break
                        if (maximum.area < targetArea-tolerance) break
                        var low = farFrom
                        var high = maxFarX
                        var searchValid = true
                        repeat(72) {
                            if (!searchValid) return@repeat
                            val mid = (low+high)*0.5
                            val candidate = trapezoid(farFrom,mid)
                            // A concave boundary can make the envelope chord
                            // self-intersect or split into islands. Abandon this
                            // shortcut and use the clipped normal-depth solver.
                            if (candidate == null || !candidate.isValid) {
                                searchValid = false
                                return@repeat
                            }
                            if (candidate.area < targetArea) low = mid else high = mid
                        }
                        if (!searchValid) break
                        val farTo = (low+high)*0.5
                        val pieceGeometry = trapezoid(farFrom,farTo) ?: break
                        if (abs(pieceGeometry.area-targetArea) > max(tolerance,targetArea*1e-5)) break
                        // Do not fail the whole command when this special
                        // trapezoid candidate is disconnected; fall back to the
                        // general clipped-depth solver below.
                        val piece = makePiece(f,pieceGeometry) ?: break
                        result.add(piece)
                        remaining = try { remaining.difference(pieceGeometry) } catch (_: Exception) { return null }
                        farFrom = farTo
                        from += frontage
                    }
                    if (result.isNotEmpty()) {
                        val tailArea = remaining.area
                        if (tailArea > max(tolerance,f.polygon.area*1e-7)) {
                            makePiece(f,remaining,abs(tailArea-targetArea)>max(tolerance,targetArea*1e-5))?.let { result.add(it) }
                        }
                        return if (result.size>=2 && abs(result.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) result else null
                    }
                }
            }
        }
        val sign=inwardSign(f,path)
        val maxDepth=max(f.maxX-f.minX,f.maxY-f.minY)*4.0+10.0
        var remaining: Geometry=f.polygon
        val result=ArrayList<SplitGeometry.Piece>()
        var from=0.0
        var guard=0
        val areaTolerance=max(1e-5,targetArea*1e-6)

        fun frontageBand(start: Double,end: Double,depth: Double): Geometry? {
            val positionStart=pathPosition(path,start) ?: return null
            val positionEnd=pathPosition(path,end) ?: return null
            val slice=correspondingSlice(path,path,start,end) ?: return null
            val sourceInterval=slice.first
            if(sourceInterval.size<2) return null
            val shifted=offsetInterval(sourceInterval,depth,sign)
            val ring=sourceInterval.map { Coordinate(it.x,it.y) } +
                shifted.asReversed().map { Coordinate(it.x,it.y) }
            if (ring.size<4) return null
            val closed=ring+ring.first()
            return try {
                val strip=factory.createPolygon(factory.createLinearRing(closed.toTypedArray()))
                f.polygon.intersection(strip)
            } catch (_: Exception) { null }
        }

        while (from+frontage<=total+EPS && guard++<499) {
            val end=from+frontage
            val maximum=frontageBand(from,end,maxDepth) ?: return null
            val available=try { remaining.intersection(maximum) } catch (_: Exception) { return null }
            if (available.area<targetArea-areaTolerance) break
            var low=0.0
            var high=maxDepth
            repeat(72) {
                val mid=(low+high)*0.5
                val band=frontageBand(from,end,mid) ?: return null
                val clipped=try { remaining.intersection(band) } catch (_: Exception) { return null }
                if (clipped.area<targetArea) low=mid else high=mid
            }
            val chosen=frontageBand(from,end,(low+high)*0.5) ?: return null
            val pieceGeometry=try { remaining.intersection(chosen) } catch (_: Exception) { return null }
            if (abs(pieceGeometry.area-targetArea)>max(areaTolerance,targetArea*1e-5)) break
            result.add(makePiece(f,pieceGeometry) ?: return null)
            remaining=try { remaining.difference(pieceGeometry) } catch (_: Exception) { return null }
            from=end
        }
        if (result.isEmpty()) return null
        val tailArea = remaining.area
        val tailTolerance = max(areaTolerance, max(1e-5, f.polygon.area*1e-7))
        if (tailArea > tailTolerance) {
            val tailIsRemainder = abs(tailArea-targetArea) > max(areaTolerance,targetArea*1e-5)
            makePiece(f,remaining,tailIsRemainder)?.let { result.add(it) }
        }
        return if (result.size>=2 && abs(result.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) result else null
    }

    private fun depthFixed(f: Frame, path: List<P>, width: Double): List<SplitGeometry.Piece>? {
        val sign=inwardSign(f,path)
        val totalSpan=max(f.maxX-f.minX,f.maxY-f.minY)*2.0+1.0
        val pieces=ArrayList<SplitGeometry.Piece>()
        var d=0.0
        var covered: Geometry=factory.createGeometryCollection(emptyArray())
        var guard=0
        while (d < totalSpan-EPS && guard++ < 500) {
            val band=depthBand(f,path,d,d+width,sign) ?: return null
            if (band.area<=EPS) break
            val fresh=try { band.difference(covered) } catch (_: Exception) { return null }
            val piece=makePiece(f,fresh, false)
            if (piece!=null) pieces.add(piece)
            covered=try { covered.union(band) } catch (_: Exception) { return null }
            d+=width
            if (d>totalSpan) break
        }
        val tail=try { f.polygon.difference(covered) } catch (_: Exception) { return null }
        makePiece(f,tail,true)?.let { pieces.add(it) }
        return if (pieces.size>=2 && abs(pieces.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) pieces else null
    }

    fun fixedWidth(
        polygon: List<Vertex>,
        width: Double,
        baseline: List<Vertex>,
        depth: Boolean = false
    ): List<SplitGeometry.Piece>? {
        if (!width.isFinite() || width<=EPS) return null
        val (f,path)=frame(polygon,baseline) ?: return null
        return if (depth) depthFixed(f,path,width) else frontageFixed(f,path,width)
    }

    fun targetArea(
        polygon: List<Vertex>,
        targetArea: Double,
        minimumWidth: Double,
        baseline: List<Vertex>,
        depth: Boolean = false
    ): List<SplitGeometry.Piece>? {
        if (!targetArea.isFinite() || targetArea<=EPS || !minimumWidth.isFinite() || minimumWidth<0.0) return null
        val (f,path)=frame(polygon,baseline) ?: return null
        if (depth) {
            val sign=inwardSign(f,path)
            val totalSpan=max(f.maxX-f.minX,f.maxY-f.minY)*2.0+1.0
            var covered: Geometry=factory.createGeometryCollection(emptyArray())
            val result=ArrayList<SplitGeometry.Piece>()
            var from=0.0
            var guard=0
            while (from < totalSpan-EPS && guard++ < 499) {
                val maxBand=depthBand(f,path,from,totalSpan,sign) ?: return null
                val available=try { maxBand.difference(covered) } catch (_: Exception) { return null }
                if (available.area <= targetArea+max(1e-6,targetArea*1e-7)) break
                var low=from+EPS
                var high=totalSpan
                repeat(64) {
                    val mid=(low+high)*0.5
                    val band=depthBand(f,path,from,mid,sign) ?: return null
                    val fresh=try { band.difference(covered) } catch (_: Exception) { return null }
                    if (fresh.area<targetArea) low=mid else high=mid
                }
                val to=(low+high)*0.5
                if (to-from<=EPS || (minimumWidth>0.0 && to-from<minimumWidth)) return null
                val band=depthBand(f,path,from,to,sign) ?: return null
                val fresh=try { band.difference(covered) } catch (_: Exception) { return null }
                result.add(makePiece(f,fresh) ?: return null)
                covered=try { covered.union(band) } catch (_: Exception) { return null }
                from=to
            }
            val tail=try { f.polygon.difference(covered) } catch (_: Exception) { return null }
            makePiece(f,tail,true)?.let { result.add(it) }
            return if (result.size>=2 && abs(result.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) result else null
        }
        val total=pathLength(path)
        if (total<=EPS) return null
        var remaining: Geometry=f.polygon
        val result=ArrayList<SplitGeometry.Piece>()
        var previous=0.0
        var guard=0
        while (remaining.area>targetArea+max(1e-6,targetArea*1e-7) && guard++<499) {
            var low=previous
            var high=total
            repeat(64) {
                val mid=(low+high)*0.5
                val cut=station(path,mid) ?: return null
                val before=halfPlane(f,cut,true) ?: return null
                val clipped=try { remaining.intersection(before) } catch (_: Exception) { return null }
                if (clipped.area<targetArea) low=mid else high=mid
            }
            val distance=(low+high)*0.5
            if (distance-previous<=EPS || (minimumWidth>0.0 && distance-previous<minimumWidth)) return null
            val cut=station(path,distance) ?: return null
            val split=splitAt(f,remaining,cut) ?: return null
            result.add(makePiece(f,split.first) ?: return null)
            remaining=split.second
            previous=distance
        }
        makePiece(f,remaining,true)?.let { result.add(it) }
        return if (result.size>=2 && abs(result.sumOf { it.area }-f.polygon.area)<=max(1e-5,f.polygon.area*1e-7)) result else null
    }
}
