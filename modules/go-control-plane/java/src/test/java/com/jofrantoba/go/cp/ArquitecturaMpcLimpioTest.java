package com.jofrantoba.go.cp;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * HAB-06 · Pruebas de arquitectura (ADR-001 MPC-Limpio ≡ JONAxMPC). Fallan si la
 * dependencia apunta hacia afuera (Control → Process → Model), si una clase de
 * persistencia (JPA/@Entity) cruza hacia Process o los contratos (ARQ-03), o si la
 * capa Process toca JDBC directamente (el acceso a BD vive en Repository/Control-Out).
 */
@AnalyzeClasses(packages = "com.jofrantoba.go.cp")
class ArquitecturaMpcLimpioTest {

    /** Ley 1: Process (casos de uso) no depende de Control-Out/Repository — solo hacia adentro. */
    @ArchTest
    static final ArchRule process_no_depende_de_control_out =
            noClasses().that().resideInAPackage("..cp.proceso..")
                    .should().dependOnClassesThat().resideInAPackage("..cp.adaptador..");

    /** Ley JONAxMPC: la capa Process no toca JDBC (el acceso a BD es de Repository/Control-Out). */
    @ArchTest
    static final ArchRule process_no_toca_jdbc =
            noClasses().that().resideInAPackage("..cp.proceso..")
                    .should().dependOnClassesThat().resideInAPackage("java.sql..");

    /** Ley 2: Process solo depende de contratos, cripto y la plataforma (no infra concreta). */
    @ArchTest
    static final ArchRule process_solo_contratos_cripto_jdk =
            classes().that().resideInAPackage("..cp.proceso..")
                    .should().onlyDependOnClassesThat().resideInAnyPackage(
                            "..cp.proceso..",
                            "com.jofrantoba.go.contracts..",
                            "com.jofrantoba.go.crypto..",
                            "java..");

    /** Ley 4 (ARQ-03): ninguna clave de persistencia JPA cruza el núcleo ni los contratos. */
    @ArchTest
    static final ArchRule nada_depende_de_jpa =
            noClasses().should().dependOnClassesThat()
                    .resideInAnyPackage("jakarta.persistence..", "javax.persistence..");
}
