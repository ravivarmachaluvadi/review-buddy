package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil

/** The method under the caret, so the Diagram tab can light its box. Call it inside a read action. */
object CaretMethod {

    /**
     * The key of the method around [offset] in [file], the same key the flows and the diagram's targets use
     * (`shop.order.OrderService#placeOrder(Order,String)`), or null outside any method. Code in a lambda is part of the
     * method around it (`getParentOfType` passes lambdas by), and so is code in an anonymous class, as in the caller walk.
     */
    fun keyAt(file: PsiFile, offset: Int): String? {
        val method = methodAt(file, offset) ?: return null
        val cls = method.containingClass?.qualifiedName ?: return null
        return JavaMembers.methodKey(cls, method)
    }

    /** The method around [offset] (its name, parameters or body), by the same rule as [keyAt]; null outside any method. */
    fun methodAt(file: PsiFile, offset: Int): PsiMethod? {
        val element = file.findElementAt(offset) ?: return null
        var method = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java, false) ?: return null
        while (method.containingClass is PsiAnonymousClass) {
            method = PsiTreeUtil.getParentOfType(method.containingClass, PsiMethod::class.java, true) ?: break
        }
        return method
    }
}
