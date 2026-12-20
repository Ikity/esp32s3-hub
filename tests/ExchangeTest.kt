package dev.dpass

import java.io.*

fun main(args:Array<String>){
    val disk=File(args[0])
    val data=ByteArray(512*1024+57){(it*33+it/137).toByte()}
    if(args[1]=="create"){
        File(args[2]).writeBytes(data)
        RandomAccessFile(disk,"rw").use{
            PhoneDisk.write(it,DiskItem(""),262144){_,_->}
            check(it.length()==(32+2*2049+262144*8)*512L)
            val n=(it.length()/512).toInt()
            val lba=n-32
            fun exchange(write:Boolean,sector:Int=lba):ByteArray {
                val mode=if(write)0x44505731 else 0x44505331
                val input=ByteArrayOutputStream()
                DataOutputStream(input).apply{
                    writeInt(mode)
                    writeInt(sector);writeInt(Int.MIN_VALUE or 32);write(data,0,16384)
                    writeInt(0);writeInt(0)
                    writeInt(sector);writeInt(32)
                }
                val result=ByteArrayOutputStream()
                DiskWire.serve(it,input.toByteArray().inputStream(),result,write){}
                return result.toByteArray()
            }
            check(runCatching{exchange(false)}.isFailure)
            check(runCatching{exchange(true,lba+1)}.isFailure)
            val result=exchange(true)
            check(result[8].toInt()==1 && result[9].toInt()==1)
            check(result.copyOfRange(10,result.size).contentEquals(data.copyOf(16384)))
        }
    }else{
        var found=false
        RandomAccessFile(disk,"r").use{
            val paths=mutableMapOf(0 to "")
            ExchangeReader(it).visit{dir,name,child,copy->
                val path=paths.getValue(dir)+"/"+name
                if(copy==null)paths[child]=path else{
                    check(path=="/My Folder/PC data.bin"){path}
                    val out=ByteArrayOutputStream()
                    copy(out){}
                    check(out.toByteArray().contentEquals(data))
                    found=true
                }
            }
        }
        check(found)
    }
}
