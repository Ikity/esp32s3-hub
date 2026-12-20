package dev.dpass

import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal typealias FileCopy=(OutputStream,()->Unit)->Unit

/** Export only the FAT32 layout created for our 1 GiB exchange disk.
 * Never interpret names from the PC as paths, or follow a cluster twice. */
internal class ExchangeReader(private val file:RandomAccessFile){
    private val used=BooleanArray(262146)
    private val fat=ByteBuffer.allocate(2049*512).order(ByteOrder.LITTLE_ENDIAN)
    private var entries=0
    private fun u16(b:ByteBuffer,i:Int)=b.getShort(i).toInt() and 65535
    private fun valid(ok:Boolean)=check(ok){"Повреждён диск обмена или изменён формат FAT32"}
    private fun read(cluster:Int,b:ByteBuffer):Int{
        valid(cluster in 2 until used.size && !used[cluster])
        used[cluster]=true
        file.seek((32+2*2049)*512L+(cluster-2)*4096L)
        file.readFully(b.array())
        return fat.getInt(cluster*4) and 0x0fffffff
    }
    private fun copy(start:Int,size:Long,out:OutputStream,active:()->Unit){
        val data=ByteBuffer.allocate(4096)
        var cluster=start
        var left=size
        while(left>0){
            active()
            cluster=read(cluster,data)
            val n=minOf(4096L,left).toInt()
            out.write(data.array(),0,n)
            left-=n
        }
    }
    fun visit(consume:(Int,String,Int,FileCopy?)->Unit){
        val b=ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        file.seek(0);file.readFully(b.array())
        valid(u16(b,11)==512 && b[13].toInt()==8 && u16(b,14)==32 && b[16].toInt()==2 &&
            b.getInt(36)==2049 && b.getInt(44)==2 && u16(b,510)==0xaa55)
        file.seek(32*512L);file.readFully(fat.array())
        val dirs=java.util.ArrayDeque<Triple<Int,Int,Int>>()
        dirs.add(Triple(0,2,0))
        val data=ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        while(dirs.isNotEmpty()){
            val (dir,start,depth)=dirs.removeFirst()
            check(depth<=32){"Слишком глубокая вложенность"}
            var cluster=start
            var lfn=""
            var expected=0
            var checksum=-1
            chain@while(cluster<0x0ffffff8){
                cluster=read(cluster,data)
                for(p in 0 until 4096 step 32){
                    val first=data[p].toInt() and 255
                    if(first==0)break@chain
                    if(first==229){lfn="";expected=0;continue}
                    val attr=data[p+11].toInt() and 255
                    if(attr==15){
                        val part=first and 31
                        if(first and 64!=0){lfn="";expected=part;checksum=data[p+13].toInt() and 255}
                        if(part !in 1..20 || part!=expected || checksum!=(data[p+13].toInt() and 255)){
                            lfn="";expected=0;continue
                        }
                        val fragment=StringBuilder()
                        for(i in intArrayOf(1,3,5,7,9,14,16,18,20,22,24,28,30)){
                            val c=u16(data,p+i)
                            if(c==0 || c==65535)break
                            fragment.append(c.toChar())
                        }
                        lfn=fragment.toString()+lfn;expected--
                        continue
                    }
                    var sum=0
                    for(i in 0..10)sum=(((sum and 1) shl 7)+(sum ushr 1)+(data[p+i].toInt() and 255)) and 255
                    val long=lfn.takeIf{it.isNotEmpty() && expected==0 && checksum==sum}
                    lfn="";expected=0
                    if(attr and 8!=0 || first==46)continue
                    fun short(offset:Int,len:Int,mask:Int):String{
                        val s=String(data.array(),p+offset,len,Charsets.ISO_8859_1).trimEnd()
                        return if(data[p+12].toInt() and mask!=0)s.lowercase() else s
                    }
                    val ext=short(8,3,16)
                    val name=long ?: (short(0,8,8)+if(ext.isEmpty())"" else ".$ext")
                    valid(name.isNotEmpty() && name!="." && name!=".." && name.none{it<' '||it=='/'||it=='\\'})
                    if(name.equals("System Volume Information",true)||name.equals("\$RECYCLE.BIN",true))continue
                    check(++entries<=10000){"Слишком много объектов"}
                    val child=(u16(data,p+20) shl 16) or u16(data,p+26)
                    if(attr and 16!=0){
                        valid(child in 2 until used.size && !used[child])
                        consume(dir,name,child,null)
                        dirs.add(Triple(child,child,depth+1))
                    }else{
                        val size=data.getInt(p+28).toLong() and 0xffffffffL
                        consume(dir,name,child){out,active->copy(child,size,out,active)}
                    }
                }
            }
        }
    }
}
