package com.enmusic.app.ui

object Ic2 {
    val SHARE = listOf("M12 3v12M7 8l5-5 5 5M5 12v8h14v-8")
    val EDIT = listOf("M4 20h4L19 9l-4-4L4 16z")
    val TRASH = listOf("M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13")
    val CHECK = listOf("M5 12l5 5 9-10")
    val SAVE = listOf("M5 3h12l2 2v16H5zM8 3v6h8")

    // Кэш аудио: панель с волной
    val CACHE = listOf("M4 5h16a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z", "M8 10v4M12 8v8M16 10v4")

    // Не кэшировать: стрелка загрузки, перечёркнутая
    val NO_CACHE = listOf("M12 4v10M8 10l4 4 4-4M5 19h14", "M4 4l16 16")

    // Очистить всё: корзина с полосками
    val CLEAR = listOf("M3 6h18M8 6V4h8v2M5 6l1 14h12l1-14", "M10 10v7M14 10v7")

    // Удалить выбранные: корзина с крестом
    val DELETE_SEL = listOf("M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13", "M10 11l4 4M14 11l-4 4")
}
