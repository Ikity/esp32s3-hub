package dev.dpass

import java.io.File
import java.io.RandomAccessFile

fun main(args:Array<String>){
    val root=DiskItem("")
    val folder=DiskItem("Test folder")
    val nested=DiskItem("nested")
    root.children+=folder
    folder.children+=nested
    val data=ByteArray(512*1024+57){(it*33+it/137).toByte()}
    File(args[1]).writeBytes(data)
    nested.children+=DiskItem("DPass.exe",data.size.toLong()){data.inputStream()}
    for(name in listOf("Тест.txt","тест.txt","1234567890123","🚀.txt")){
        root.children+=DiskItem(name,0){byteArrayOf().inputStream()}
    }
    repeat(190){folder.children+=DiskItem("test-$it.txt",1){byteArrayOf(65).inputStream()}}
    RandomAccessFile(args[0],"rw").use { PhoneDisk.write(it,root){_,_->} }
}
