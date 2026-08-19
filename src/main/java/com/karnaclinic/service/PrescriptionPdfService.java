package com.karnaclinic.service;

import java.io.ByteArrayOutputStream;

import org.springframework.stereotype.Service;

import com.itextpdf.text.Document;
import com.itextpdf.text.Element;
import com.itextpdf.text.Font;
import com.itextpdf.text.Paragraph;
import com.itextpdf.text.pdf.PdfWriter;

import com.karnaclinic.entity.Prescription;

@Service
public class PrescriptionPdfService {

	public byte[] generatePrescriptionPdf(Prescription prescription) {

		try {

			ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

			Document document = new Document();

			PdfWriter.getInstance(document, outputStream);

			document.open();

			Font titleFont = new Font(Font.FontFamily.HELVETICA, 20, Font.BOLD);

			Font headingFont = new Font(Font.FontFamily.HELVETICA, 13, Font.BOLD);

			Paragraph title = new Paragraph("Karna Clinic", titleFont);

			title.setAlignment(Element.ALIGN_CENTER);

			document.add(title);

			Paragraph sub = new Paragraph("Digital Prescription\n\n");

			sub.setAlignment(Element.ALIGN_CENTER);

			document.add(sub);

			document.add(new Paragraph("Patient Name : " + prescription.getPatientName()));

			document.add(new Paragraph("Age : " + prescription.getPatientAge() + "\n\n"));

			addSection(document, headingFont, "Diagnosis", prescription.getDiagnosis());

			addSection(document, headingFont, "Medicines", prescription.getMedicines());

			addSection(document, headingFont, "Dosage", prescription.getDosage());

			addSection(document, headingFont, "Doctor Advice", prescription.getAdvice());

			addSection(document, headingFont, "Follow Up", prescription.getFollowUp());

			document.add(new Paragraph("\n\nDoctor Signature\nKarna Clinic"));

			document.close();

			return outputStream.toByteArray();

		} catch (Exception e) {

			throw new RuntimeException("PDF generation failed");

		}

	}

	private void addSection(Document document, Font font, String title, String value) throws Exception {

		document.add(new Paragraph(title, font));

		document.add(new Paragraph(value == null ? "-" : value));

		document.add(new Paragraph("\n"));

	}

}