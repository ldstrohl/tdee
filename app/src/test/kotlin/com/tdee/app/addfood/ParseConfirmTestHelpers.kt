package com.tdee.app.addfood

internal fun ParseConfirmViewModel.setName(index: Int, v: String) = updateItem(index) { it.copy(name = v) }
internal fun ParseConfirmViewModel.setKcal(index: Int, v: String) = updateItem(index) { it.copy(kcal = v) }
internal fun ParseConfirmViewModel.setProteinG(index: Int, v: String) = updateItem(index) { it.copy(proteinG = v) }
internal fun ParseConfirmViewModel.setCarbG(index: Int, v: String) = updateItem(index) { it.copy(carbG = v) }
internal fun ParseConfirmViewModel.setFactor(index: Int, v: String) = updateItem(index) { it.copy(factor = v) }
