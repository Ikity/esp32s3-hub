package dev.dpass

import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** FAT32 superfloppy, no partition table. Everything is staged on the phone.
 * The USB peer can only request sectors from this immutable snapshot. */
internal class DiskItem(val name:String, val size:Long=0, val open:(()->InputStream)?=null) {
    val children=ArrayList<DiskItem>()
    val directory get()=open==null
    var first=0
    var count=0
    var display=""
    var alias=""
}

internal object PhoneDisk {
    private const val LABEL="DPASS USB  "
    private const val RESERVED=32
    private fun buffer(n:Int)=ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.text(pos:Int,value:String){
        position(pos);put(value.toByteArray(Charsets.US_ASCII))
    }
    private fun clean(name:String):String {
        val s=name.map { if(it<' ' || it in "\"*/:<>?\\|") '_' else it }.joinToString("")
            .trimEnd(' ','.').ifEmpty{"file"}
        require(s.length<=255){"Слишком длинное имя: $s"}
        return s
    }
    private fun names(parent:DiskItem){
        val used=hashSetOf<String>()
        for(child in parent.children){
            val name=clean(child.name)
            val split=name.lastIndexOf('.').takeIf{it>0}?:name.length
            var candidate=name
            var i=2
            while(!used.add(candidate.uppercase(Locale.ROOT))){
                candidate=name.take(split)+" (${i++})"+name.drop(split)
                require(candidate.length<=255){"Слишком длинное имя: $name"}
            }
            child.display=candidate
        }
        var index=1
        for(child in parent.children){
            val ext=child.display.substringAfterLast('.',"").uppercase(Locale.ROOT)
                .filter{it in 'A'..'Z'||it in '0'..'9'}.take(3)
            var base:String
            do { base="DP"+(index++).toString().padStart(6,'0') }
            while(!used.add(if(ext.isEmpty())base else "$base.$ext"))
            child.alias=base+ext.padEnd(3)
        }
    }
    private fun entry(b:ByteBuffer,name:String,attr:Int,cluster:Int,size:Long=0){
        val p=b.position()
        b.text(p,name)
        b.put(p+11,attr.toByte())
        val date=((2026-1980)*512+33).toShort()
        for(i in intArrayOf(16,18,24)) b.putShort(p+i,date)
        b.putShort(p+20,(cluster ushr 16).toShort())
        b.putShort(p+26,cluster.toShort())
        b.putInt(p+28,size.toInt())
        b.position(p+32)
    }
    private val slots=intArrayOf(1,3,5,7,9,14,16,18,20,22,24,28,30)
    private fun longName(b:ByteBuffer,item:DiskItem){
        val checksum=item.alias.fold(0){s,c-> (((s and 1) shl 7)+(s ushr 1)+c.code) and 255 }
        val n=(item.display.length+12)/13
        for(part in n downTo 1){
            val p=b.position()
            b.put(p,(part+if(part==n)64 else 0).toByte())
            b.put(p+11,15)
            b.put(p+13,checksum.toByte())
            for(i in slots.indices){
                val j=(part-1)*13+i
                val ch=item.display.getOrNull(j)?.code ?: if(j==item.display.length)0 else 0xffff
                b.putShort(p+slots[i],ch.toShort())
            }
            b.position(p+32)
        }
    }
    fun write(out:RandomAccessFile,root:DiskItem,minClusters:Int=66000,progress:(Long,Long)->Unit){
        val items=mutableListOf(root)
        var total=0L
        var cursor=0
        while(cursor<items.size){
            val item=items[cursor++]
            require(item.size in 0..0xffffffffL){"FAT32: неизвестный размер или файл от 4 ГиБ: ${item.name}"}
            total+=item.size
            require(total<=32L*1024*1024*1024){"Набор больше 32 ГиБ"}
            names(item)
            items.addAll(item.children)
        }
        var spc=8
        while(spc<64 && total/(spc*512)>524288) spc*=2
        val chunk=spc*512
        var next=2
        for(item in items){
            val bytes=if(item.directory) (3L+item.children.sumOf{1+(it.display.length+12)/13})*32 else item.size
            item.count=((bytes+chunk-1)/chunk).toInt()
            item.first=if(item.count==0)0 else next
            next+=item.count
        }
        val clusters=maxOf(minClusters,next-2+128)
        val fatSectors=(clusters+2+127)/128
        val dataSector=RESERVED+2*fatSectors
        val sectors=dataSector+clusters*spc
        out.setLength(0)
        out.setLength(sectors*512L)
        val boot=buffer(512).apply {
            put(0,0xeb.toByte());put(1,0x58);put(2,0x90.toByte());text(3,"MSDOS5.0")
            putShort(11,512);put(13,spc.toByte());putShort(14,RESERVED.toShort())
            put(16,2);put(21,0xf8.toByte());putShort(24,63);putShort(26,255)
            putInt(32,sectors);putInt(36,fatSectors);putInt(44,2)
            putShort(48,1);putShort(50,6);put(64,0x80.toByte());put(66,0x29)
            putInt(67,System.nanoTime().toInt());text(71,LABEL);text(82,"FAT32   ")
            putShort(510,0xaa55.toShort())
        }
        val info=buffer(512).apply {
            putInt(0,0x41615252);putInt(484,0x61417272)
            putInt(488,clusters+2-next);putInt(492,next);putInt(508,0xaa550000.toInt())
        }
        for(start in longArrayOf(0,6)){
            out.seek(start*512);out.write(boot.array());out.write(info.array())
        }
        val fat=buffer(fatSectors*512)
        fat.putInt(0,0x0ffffff8);fat.putInt(4,0x0fffffff)
        for(item in items) for(i in 0 until item.count){
            fat.putInt(4*(item.first+i),if(i==item.count-1)0x0fffffff else item.first+i+1)
        }
        out.seek(RESERVED*512L);repeat(2){out.write(fat.array())}
        var done=0L
        val block=ByteArray(65536)
        fun position(item:DiskItem)=dataSector*512L+(item.first-2L)*chunk
        for(dir in items.filter{it.directory}){
            val b=buffer(dir.count*chunk)
            if(dir===root)entry(b,LABEL,8,0)
            for(child in dir.children){
                longName(b,child)
                entry(b,child.alias,if(child.directory)0x10 else 0x21,child.first,child.size)
            }
            out.seek(position(dir))
            if(dir!==root)out.seek(out.filePointer+64)
            out.write(b.array(),0,b.position())
            for(child in dir.children.filter{it.directory}){
                val dots=buffer(64)
                entry(dots,".          ",16,child.first)
                entry(dots,"..         ",16,if(dir===root)0 else dir.first)
                out.seek(position(child));out.write(dots.array())
            }
        }
        for(item in items){
            val open=item.open?:continue
            progress(done,total)
            if(item.size>0)out.seek(position(item))
            open().use { input->
                var left=item.size
                while(left>0){
                    val n=input.read(block,0,minOf(left,block.size.toLong()).toInt())
                    check(n>0){"Недостаточно данных: ${item.name}"}
                    out.write(block,0,n);left-=n;done+=n
                    progress(done,total)
                }
                check(input.read()==-1){"Изменился размер: ${item.name}"}
            }
        }
    }
}
