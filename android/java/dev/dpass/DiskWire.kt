package dev.dpass

import java.io.*

internal object DiskWire {
    fun serve(image:RandomAccessFile,source:InputStream,sink:OutputStream,writable:Boolean,mounted:()->Unit){
        val input=DataInputStream(BufferedInputStream(source,16384))
        val output=DataOutputStream(sink)
        val sectors=image.length()/512
        val mode=if(writable)0x44505731 else 0x44505331 // DPW1 / DPS1
        output.writeInt(mode);output.writeInt(sectors.toInt())
        val error=if(writable)"Обновите USB Storage через OTA для записи" else "Проверьте прошивку USB Storage"
        check(runCatching{input.readInt()}.getOrNull()==mode){error}
        val bytes=ByteArray(16384)
        var first=true
        var dirty=false
        while(true){
            val lba=try{input.readInt()}catch(e:EOFException){if(!first)return else throw e}
            val op=input.readInt()
            if(op==0){
                if(dirty){image.fd.sync();dirty=false}
                output.write(1);continue
            }
            val count=op and Int.MAX_VALUE
            check(count in 1..32 && lba>=0 && lba.toLong()+count<=sectors){"Недопустимый сектор"}
            image.seek(lba*512L)
            if(op<0){
                check(writable){"Диск только для чтения"}
                input.readFully(bytes,0,count*512)
                image.write(bytes,0,count*512)
                dirty=true
                output.write(1)
            }else{
                image.readFully(bytes,0,count*512)
                output.write(bytes,0,count*512)
            }
            if(first){first=false;mounted()}
        }
    }
}
